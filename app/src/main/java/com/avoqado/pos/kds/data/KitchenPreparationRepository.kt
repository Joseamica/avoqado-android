package com.avoqado.pos.kds.data

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.lan.KdsComanda
import com.avoqado.pos.core.data.lan.KdsComandaItem
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.local.database.SyncIntentEntity
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.CargaDeFondo
import com.avoqado.pos.core.data.network.ColaConReloj
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.sync.SyncIntentTypes
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.kds.domain.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import androidx.room.withTransaction

/**
 * hz:74e85c6b:D2: lo que se le manda a una pantalla que no recibió [comanda]. Antes van [avancesDeOtros], tal como llegaron: los que esta
 * caja guardó de otros aparatos y el SERVIDOR todavía no confirma; si su dueño ya se fue, nadie más los tiene. Los propios no van aquí: los
 * lleva [PreparationDeliveryService], que también le avisa a esa pantalla si el SERVIDOR los rechaza.
 */
data class ComandaTardia(val comanda: KdsComanda, val avancesDeOtros: List<PreparationPeerProgress> = emptyList())

/** Shared by kitchen and floor. The server owns the baseline; Room owns unacknowledged local actions. */
@Singleton
class KitchenPreparationRepository @Inject constructor(
    private val storage: SecureStorage, private val client: OkHttpClient,
    private val cache: CachedPayloadDao, private val intents: SyncIntentDao,
    private val outbox: SyncOutbox, private val roles: RoleManager,
    private val draftStore: com.avoqado.pos.tables.data.TableRoundDraftStore? = null,
    private val delivery: PreparationDeliveryService? = null,
    private val database: com.avoqado.pos.core.data.local.database.AvoqadoDatabase? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private val _capabilities = MutableStateFlow(PreparationCapabilities())
    val capabilities = _capabilities.asStateFlow()
    private val _notice = MutableStateFlow<String?>(null)
    val notice = _notice.asStateFlow()
    private var venue: String? = null
    private var capabilityGeneration = 0L
    private suspend fun <T> atomic(block: suspend () -> T): T =
        if (database == null) block() else database.withTransaction { block() }

    // Planes libres B3 (Codex b3 r1 #1): el plan que de verdad trae la pantalla de cocina, no un «Pro» fijo. Si ningún plan la trae, el
    // 403 sigue diciendo que falta el acceso a las comandas (Codex b3 r2 #1: la función puede venir suelta y faltar el permiso).
    private fun requierePlan(conAcceso: Boolean = false): String {
        val plan = PlanManager(storage).requiredTierLabel("KITCHEN_DISPLAY") ?: "Pro"
        return when {
            plan != PlanManager.NINGUN_PLAN -> "La preparación por producto requiere $plan" + if (conAcceso) " y acceso a las comandas." else "."
            conAcceso -> "La preparación por producto necesita acceso a las comandas."
            else -> "La preparación por producto no se incluye en los planes."
        }
    }
    // Codex b3 r3 #1: la lista contesta 403 por el PLAN (el candado de funciones manda `featureCode`) o por el PERMISO (no lo manda).
    // Un cuerpo que no se entiende conserva el aviso con los dos motivos.
    // Codex b3 r4 #1: y el candado del propio servicio (`FEATURE_ACCESS_REQUIRED`, sin `featureCode`) también es el plan.
    private fun avisoDel403(body: String): String = when (runCatching {
        json.parseToJsonElement(body).jsonObject.let { "featureCode" in it || it["code"]?.jsonPrimitive?.contentOrNull == "FEATURE_ACCESS_REQUIRED" }
    }.getOrNull()) {
        true -> requierePlan()
        false -> "La preparación por producto necesita acceso a las comandas."
        null -> requierePlan(conAcceso = true)
    }
    private fun rowKey(venueId: String, line: PreparationLine) = "preparation:$venueId:${line.stableKey}"
    private fun cached(venueId: String, value: PreparationLocalLine) = CachedPayloadEntity(
        rowKey(venueId, value.base), venueId, json.encodeToString(PreparationLocalLine.serializer(), value), System.currentTimeMillis())
    private suspend fun get(path: String, enFondo: Boolean = false): Pair<Int, String> = withContext(Dispatchers.IO) {
        val token = storage.accessToken ?: error("Sin sesión")
        client.newCall(Request.Builder().url("${ApiConstants.BASE_URL}/mobile/$path")
            // Nadie la pidió: ni su 403 abre el PIN de gerente ni su 500 pone la caja «Sin conexión». Con [CargaDeFondo], sólo lo del PIN.
            .apply { if (enFondo) tag(ColaConReloj::class.java, ColaConReloj) }
            .apply { if (enFondo || CargaDeFondo.activa()) header(ForbiddenInterceptor.BACKGROUND_HEADER, "1") }
            .header("Authorization", "Bearer $token").build()).execute().use { it.code to it.body?.string().orEmpty() }
    }

    /** Restore confirmed capability without putting a network request ahead of local work. */
    suspend fun restoreCapabilities(venueId: String) = mutex.withLock {
        if (storage.venueId != venueId) return@withLock
        if (venue != venueId) {
            venue = venueId
            _capabilities.value = PreparationCapabilities()
            _notice.value = null
            cache.get("preparation_capabilities:$venueId")?.let {
                if (storage.venueId == venueId && it.venueId == venueId) {
                    _capabilities.value = runCatching { json.decodeFromString<PreparationCapabilities>(it.json) }
                        .getOrDefault(PreparationCapabilities())
                }
            }
        }
    }

    suspend fun refreshCapabilities(venueId: String) {
        restoreCapabilities(venueId)
        if (storage.venueId != venueId) return
        val epoch = mutex.withLock { ++capabilityGeneration }
        try {
            val (code, body) = get("venues/$venueId/kds/capabilities")
            mutex.withLock {
                if (storage.venueId != venueId || venue != venueId || epoch != capabilityGeneration) return@withLock
                if (code == 401) {
                    _notice.value = "Tu sesión necesita validarse para sincronizar. Lo guardado se conserva."
                    return@withLock
                }
                if (code == 404 || code == 403) {
                    _capabilities.value = PreparationCapabilities()
                    _notice.value = if (code == 404) "El servidor necesita actualizarse para usar preparación por producto."
                        else requierePlan(conAcceso = true)
                } else {
                    check(code in 200..299) { "No se pudo verificar preparación" }
                    val capability = json.decodeFromString<PreparationCapabilitiesResponse>(body).data
                    _capabilities.value = if (capability.version == 1) capability else PreparationCapabilities()
                    _notice.value = if (!capability.enabled) requierePlan() else null
                }
                cache.upsert(CachedPayloadEntity("preparation_capabilities:$venueId", venueId,
                    json.encodeToString(PreparationCapabilities.serializer(), _capabilities.value), System.currentTimeMillis()))
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { mutex.withLock {
            if (storage.venueId == venueId && venue == venueId && epoch == capabilityGeneration)
                _notice.value = "Sin conexión: se usa lo último que se guardó en este aparato."
        } }
        if (storage.venueId == venueId) delivery?.wake(venueId)
    }

    fun can(action: PreparationAction) = (!action.priority || (_capabilities.value.enabled && _capabilities.value.version == 1 && _capabilities.value.urgencyVersion == 1)) &&
        action.permissions.all { roles.hasVenuePermission(it) }

    /**
     * D17: «Liberar» DESDE LA PANTALLA DE COCINA con «La cocina puede liberar tiempos» prendido: sólo pide `orders:update` (el rol de
     * cocina), igual que el SERVIDOR al reproducirlo. Sólo para la pantalla de cocina (Codex r4 B4): «Servicio y entregas» de la caja
     * sigue pidiendo lo de siempre. El valor es el último confirmado en este aparato (también sin red).
     */
    fun permissionsFor(action: PreparationAction): List<String> =
        if (action == PreparationAction.RELEASE && _capabilities.value.kitchenCanRelease) listOf("orders:update") else action.permissions
    fun canFromKitchen(action: PreparationAction) = if (action == PreparationAction.RELEASE)
        _capabilities.value.kitchenCanRelease && permissionsFor(action).all { roles.hasVenuePermission(it) } else can(action)
    fun negotiated(venueId: String) = venue == venueId && _capabilities.value.version == 1 && _capabilities.value.enabled

    private data class RoundProof(val localOrderId: String? = null, val reason: String? = null)
    private fun roundProof(venueId: String, orderId: String, record: SyncIntentEntity?, acceptedInCheck: Boolean = false): RoundProof {
        if (record == null) return RoundProof(reason = if (acceptedInCheck) null else "La ronda se está confirmando. Espera un momento.")
        if (record.venueId != venueId || record.type != SyncIntentTypes.ADD_ITEMS) return RoundProof(reason = "Esta ronda no pertenece a la cuenta. Actualiza antes de continuar.")
        val payload = runCatching { json.parseToJsonElement(record.payloadJson).jsonObject }.getOrNull()
            ?: return RoundProof(reason = "La ronda guardada necesita revisarse. No se borró.")
        val local = runCatching { payload["localOrderId"]?.jsonPrimitive?.contentOrNull }.getOrNull()
        val order = runCatching { payload["orderId"]?.jsonPrimitive?.contentOrNull }.getOrNull()
        val refs = listOfNotNull(local, order)
        val bound = refs.isNotEmpty() && refs.all { ref ->
            ref.isNotBlank() && (ref == orderId || draftStore?.loadResolved(venueId, ref)?.first == orderId)
        }
        if (!bound) return RoundProof(reason = "Esta ronda no pertenece a la cuenta. Actualiza antes de continuar.")
        if (record.status == SyncIntentEntity.STATUS_REJECTED) return RoundProof(local,
            "La ronda no fue aceptada: " + (record.message ?: "revisa la cola de sincronización") + ". No se puede cambiar su preparación.")
        if (record.status !in setOf(SyncIntentEntity.STATUS_PENDING, SyncIntentEntity.STATUS_HELD, SyncIntentEntity.STATUS_ACKED))
            return RoundProof(local, "La ronda guardada necesita revisarse. No se borró.")
        return RoundProof(local)
    }
    private suspend fun validateDraftOrigins(venueId: String, selected: List<PreparationLine>) {
        check(selected.all { it.unavailableReason == null }) { selected.firstNotNullOfOrNull { it.unavailableReason }.orEmpty() }
        val tracked = selected.filter { it.draftRoundKey != null }
        if (tracked.isEmpty()) return
        val groups = tracked.groupBy { it.draftRoundKey!! }
        val records = intents.preparationStatuses(venueId, groups.keys.toList()).associateBy { it.id }
        withContext(Dispatchers.IO) {
            val orderId = tracked.first().orderId ?: error("Falta la cuenta de la ronda")
            val acceptedIds = draftStore?.load(venueId, orderId)?.cachedCheck?.items?.mapNotNull { it.externalId }?.toSet().orEmpty()
            for ((key, rows) in groups) {
                val proof = roundProof(venueId, orderId, records[key], rows.all { it.externalId != null && it.externalId in acceptedIds })
                check(proof.reason == null) { proof.reason.orEmpty() }
            }
        }
    }

    suspend fun localPage(venueId: String, orderId: String?, cursor: String? = null, history: Boolean = false, folio: String? = null): PreparationPage? {
        check(storage.venueId == venueId) { "Cambió la sucursal" }
        if (orderId == null || draftStore == null) return null
        val offset = if (cursor == null) 0 else {
            require(cursor.startsWith("draft:")) { "Actualiza las rondas guardadas antes de cargar más." }
            requireNotNull(cursor.removePrefix("draft:").toIntOrNull()?.takeIf { it >= 0 }) { "Actualiza las rondas guardadas antes de cargar más." }
        }
        val (canonical, snapshot) = withContext(Dispatchers.IO) { draftStore.loadResolved(venueId, orderId) }
        val acceptedIds = snapshot.cachedCheck?.items?.mapNotNull { it.externalId }?.toSet().orEmpty()
        val acceptedRounds = mutableSetOf<String>()
        val (visible, total) = withContext(Dispatchers.IO) {
            var count = 0
            val rows = mutableListOf<PreparationLine>()
            for ((key, lines) in snapshot.rounds.entries.sortedWith(compareBy({ snapshot.createdAtLocal[it.key] ?: 0L }, { it.key }))) {
                val stamped = com.avoqado.pos.tables.data.stampTableRoundLines(lines, key)
                if (stamped.isNotEmpty() && stamped.all { it.externalId in acceptedIds }) acceptedRounds.add(key)
                val config = snapshot.preparationRouting[key]
                val seeded = com.avoqado.pos.tables.data.seedTableRoundPreparation(lines, key, canonical,
                    snapshot.cachedCheck?.orderNumber ?: folio ?: "Pedido local", config ?: com.avoqado.pos.printing.routing.PrintConfig())
                for (row in seeded) {
                    if (count >= offset && rows.size < 50) rows.add(row.copy(draftRoundKey = key,
                        unavailableReason = "Actualiza la cuenta para confirmar su estación de preparación.".takeIf { config == null }))
                    count++
                }
            }
            rows.toList() to count
        }
        require(offset <= total) { "Las rondas guardadas cambiaron. Actualiza antes de cargar más." }
        check(storage.venueId == venueId) { "Cambió la sucursal" }
        val keys = visible.mapNotNull { it.draftRoundKey }.distinct()
        val records = if (keys.isEmpty()) emptyMap() else intents.preparationStatuses(venueId, keys).associateBy { it.id }
        val approved = withContext(Dispatchers.IO) {
            val proofs = keys.associateWith { roundProof(venueId, canonical, records[it], it in acceptedRounds) }
            visible.map { row -> row.copy(localOrderId = proofs[row.draftRoundKey]?.localOrderId,
                unavailableReason = proofs[row.draftRoundKey]?.reason ?: row.unavailableReason) }
        }
        check(storage.venueId == venueId) { "Cambió la sucursal" }
        val rows = merge(venueId, approved, acceptBaseline = false)
        val next = offset + rows.size
        return PreparationPage(1, rows, total, next < total, "draft:$next".takeIf { next < total }, 50)
    }

    private fun pageKey(venueId: String, orderId: String?, cursor: String?, history: Boolean) =
        "preparation_page:$venueId:${orderId.orEmpty()}:${cursor.orEmpty()}" + if (history) ":history" else ""

    private fun validatePage(page: PreparationPage, orderId: String?) {
        require(page.version == 1 && page.limit in 1..50 && page.items.size <= page.limit && page.total >= page.items.size &&
            (!page.hasMore || !page.nextCursor.isNullOrBlank()) && page.items.map { it.stableKey }.distinct().size == page.items.size &&
            page.items.all { it.preparation.validFor(it.quantity) && (orderId == null || it.orderId == orderId) }) {
            "Los productos guardados necesitan actualizarse. No se borraron."
        }
    }

    suspend fun savedPage(venueId: String, orderId: String? = null, cursor: String? = null, history: Boolean = false): PreparationPage? {
        check(storage.venueId == venueId) { "Cambió la sucursal" }
        val saved = if (cursor?.startsWith("saved:") == true) null else cache.get(pageKey(venueId, orderId, cursor, history))
        if (saved == null) {
            if (orderId == null || history) return null
            val prefix = "preparation:$venueId:"
            val after = cursor?.takeIf { it.startsWith("saved:") }?.removePrefix("saved:").orEmpty()
            require(after.isEmpty() || after.startsWith(prefix)) { "Actualiza los productos guardados antes de cargar más." }
            val token = "\"orderId\":" + JsonPrimitive(orderId).toString()
            val total = cache.preparationLineCount(venueId, prefix, token)
            if (total == 0) return null
            val records = cache.preparationLinePage(venueId, prefix, token, after)
            val rows = records.take(50).map { record ->
                val line = json.decodeFromString<PreparationLocalLine>(record.json).base
                check(record.venueId == venueId && record.cacheKey == rowKey(venueId, line) && line.draftRoundKey == null) { "Revisa los productos guardados. No se borraron." }
                line
            }
            val page = PreparationPage(1, rows, total, records.size > 50,
                records.take(50).lastOrNull()?.cacheKey?.let { "saved:$it" }.takeIf { records.size > 50 }, cachedOnly = true)
            validatePage(page, orderId)
            val projected = merge(venueId, rows, acceptBaseline = false)
            check(storage.venueId == venueId) { "Cambió la sucursal" }
            return page.copy(items = projected)
        }
        check(storage.venueId == venueId && saved.venueId == venueId) { "Cambió la sucursal" }
        val page = json.decodeFromString<PreparationPageResponse>(saved.json).data
        validatePage(page, orderId)
        val rows = merge(venueId, page.items, acceptBaseline = false)
        check(storage.venueId == venueId) { "Cambió la sucursal" }
        return page.copy(items = rows)
    }

    /** One page per user gesture; a total and Load more preserve the whole list. */
    suspend fun page(venueId: String, orderId: String? = null, cursor: String? = null, history: Boolean = false,
        /** Sin avisos y sin contestar con lo guardado: el fallo sale tal cual ([guardarParaSinRed]). */
        enFondo: Boolean = false): PreparationPage {
        val sesion = storage.generacion
        val serverCursor = cursor?.takeUnless { it.startsWith("saved:") }
        val suffix = buildList {
            add("limit=50")
            if (history) add("history=true")
            orderId?.let { add("orderId=${java.net.URLEncoder.encode(it, "UTF-8")}") }
            serverCursor?.let { add("cursor=${java.net.URLEncoder.encode(it, "UTF-8")}") }
        }.joinToString("&")
        val cacheKey = pageKey(venueId, orderId, serverCursor, history)
        try {
            val (code, body) = get("venues/$venueId/kds/preparation?$suffix", enFondo)
            if (code !in 200..299) throw PreparationRequestException(code, when (code) {
                401 -> "Tu sesión necesita validarse para sincronizar. Lo guardado se conserva."
                403 -> avisoDel403(body)
                else -> "No se pudieron cargar los productos"
            })
            check(storage.venueId == venueId) { "Cambió la sucursal" }
            check(!enFondo || storage.generacion == sesion) { "Cambió la sesión" }
            val page = json.decodeFromString<PreparationPageResponse>(body).data
            validatePage(page, orderId)
            if (!enFondo) _notice.value = null
            val projected = merge(venueId, page.items)
            cache.upsert(CachedPayloadEntity(cacheKey, venueId, body, System.currentTimeMillis()))
            return page.copy(items = projected)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (enFondo || e is PreparationRequestException && e.status < 500) throw e
            if (e !is java.io.IOException && e !is PreparationRequestException) throw e
            check(storage.venueId == venueId) { "Cambió la sucursal" }
            val saved = savedPage(venueId, orderId, cursor, history) ?: throw e
            _notice.value = "Sin conexión. Se muestran los últimos productos guardados y las acciones pendientes."
            return saved
        }
    }

    private val guardando = Mutex()

    /**
     * hz:9a3fa1e1:D1: deja en el aparato la preparación de una cuenta leída con internet, para poder liberarla si después se cae la red:
     * al confirmarse, su ronda sale del borrador y nadie más la tenía. En silencio y de una en una (la respuesta vieja no pisa la nueva).
     * @return `true` si ya no hay que insistir con esta cuenta como está (guardada, o el SERVIDOR dijo que no); `false`, con la siguiente lectura.
     */
    suspend fun guardarParaSinRed(venueId: String, orderId: String): Boolean = guardando.withLock {
        try {
            restoreCapabilities(venueId)
            if (!negotiated(venueId)) return false // sin plan o sin permiso: ninguna petición
            var cursor: String? = null
            // ponytail: hasta 4 páginas (200 productos por cuenta); lo que siga se baja al abrir la hoja, como antes.
            for (pagina in 1..4) cursor = page(venueId, orderId, cursor, enFondo = true).takeIf { it.hasMore }?.nextCursor ?: break
            limpiarLoViejo()
            true
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { e is PreparationRequestException && e.status in 400..499 && e.status != 401 }
    }

    private var limpio = false
    /** Una vez por arranque y sólo tras guardar con internet: lo borrado se puede volver a bajar. Si falla, sigue ahí hasta el siguiente. */
    private suspend fun limpiarLoViejo() {
        if (limpio) return
        limpio = true
        try {
            val sinResolver = productosDe(cache.avancesSinResolver())
            // ponytail: un SQLite viejo admite 999 valores por consulta y la lista va dos veces; con más sin resolver, no se borra nada.
            if (sinResolver.size <= 400) cache.purgarPreparacionVieja(System.currentTimeMillis() - GUARDADO_VIEJO_MS, sinResolver)
        } catch (e: CancellationException) { throw e } catch (_: Exception) { }
    }

    suspend fun merge(venueId: String, rows: List<PreparationLine>, acceptBaseline: Boolean = true): List<PreparationLine> = mutex.withLock {
        atomic {
        require(rows.size <= 100)
        if (rows.isEmpty()) return@atomic emptyList()
        val stored = cache.preparationSnapshots(venueId, rows.map { rowKey(venueId, it) }).associateBy { it.cacheKey }
        // hz:74e85c6b:D2: productos que nacen aquí o cuyo estado confirmado cambió: un avance de otro aparato pudo llegar antes que ellos.
        val porConciliar = mutableSetOf<String>()
        val local = rows.map { row ->
            val previous = stored[rowKey(venueId, row)]?.let { runCatching { json.decodeFromString<PreparationLocalLine>(it.json) }.getOrNull() }
            // hz:74e85c6b:D2 (Codex plan r2 H6): el tablero mezcla junto con lo del SERVIDOR las tarjetas que llegaron por el WiFi. Ésas no
            // confirman nada: su estado ya se guardó al recibirlas, y aquí borrarían los ids que esta línea ya tenía del SERVIDOR.
            val confirma = acceptBaseline && !(row.id.startsWith("local:") && previous?.base?.id?.startsWith("local:") == false)
            var baseline = if (previous == null || confirma && row.preparationRevision >= previous.base.preparationRevision) row else previous.base
            if (!acceptBaseline && baseline.id.startsWith("local:") && row.id.startsWith("local:"))
                baseline = baseline.copy(orderId = row.orderId, localOrderId = row.localOrderId,
                    unavailableReason = row.unavailableReason, draftRoundKey = row.draftRoundKey)
            if (previous == null || previous.base.preparationRevision != baseline.preparationRevision || previous.base.preparation != baseline.preparation)
                porConciliar.add(baseline.stableKey)
            PreparationLocalLine(baseline, previous?.effects.orEmpty().filter { it.expectedRevision >= baseline.preparationRevision })
        }
        val ids = local.flatMap { it.effects.map(PreparationEffect::intentId) }.distinct()
        val statuses = ids.chunked(200).flatMap { intents.preparationStatuses(venueId, it) }.associateBy { it.id }
        val rejected = statuses.values.filter { it.status == SyncIntentEntity.STATUS_REJECTED }.map { it.id }.toSet()
        if (rejected.isNotEmpty()) _notice.value = "Una acción no fue aceptada: ${(statuses[rejected.first()]?.message ?: "otro compañero cambió el producto").trimEnd().removeSuffix(".")}. Revisa su estado antes de repetirla."
        // hz:6ee38407:D2: un avance ya confirmado cuya revisión de ACK (la del SERVIDOR) ya está en la línea base también sobra. Tras
        // «Terminar comanda» en otra pantalla, los avances encolados aquí vuelven con `yaAplicada` y una revisión MENOR que la que esta
        // tablet proyectó: sin esto se quedaban «pendientes» para siempre y su proyección tronaba.
        val confirmadas = statuses.values.filter { it.status == SyncIntentEntity.STATUS_ACKED }
            .associate { it.id to revisionesDelAck(it.resultJson) }
        val corrected = local.map { saved -> saved.copy(effects = saved.effects.filterNot {
            it.intentId in rejected || (confirmadas[it.intentId]?.get(saved.base.id) ?: Int.MAX_VALUE) <= saved.base.preparationRevision
        }) }
        val recibos = if (porConciliar.isEmpty()) emptyMap() else cache.recibosPorProducto(venueId)
        val conciliadas = corrected.map { if (it.base.stableKey in porConciliar) conciliar(it, recibos[it.base.stableKey].orEmpty()) else it }
        cache.upsertAll(conciliadas.map { cached(venueId, it) })
        // hz:74e85c6b:D2: por fila. Una cuya cadena se rompió (rechazaron el avance anterior a los suyos) tumbaba el tablero entero.
        conciliadas.map { linea ->
            runCatching { linea.projected() }.getOrElse { e ->
                if (rejected.isEmpty()) _notice.value = e.message
                linea.hastaDondeEncadena()
            }
        }
        }
    }

    /** `resultJson.items` de un ACK de avance: id de la fila → su revisión en el SERVIDOR. Ilegible o sin renglones: vacío (nada se suelta). */
    private fun revisionesDelAck(resultJson: String?): Map<String, Int> = runCatching {
        json.parseToJsonElement(resultJson ?: return emptyMap()).jsonObject["items"]!!.jsonArray.mapNotNull { item ->
            val o = item.jsonObject
            o["id"]?.jsonPrimitive?.contentOrNull?.let { id -> o["preparationRevision"]?.jsonPrimitive?.intOrNull?.let { id to it } }
        }.toMap()
    }.getOrDefault(emptyMap())

    // MARK: - hz:74e85c6b:D2: la comanda que llega tarde a su pantalla lleva el estado de cada producto

    /** El producto de una comanda del WiFi, con la misma identidad que le da el tablero de cocina. `null` = de un solo «Listo». */
    private fun lineaDe(comanda: KdsComanda, item: KdsComandaItem): PreparationLocalLine? = item.preparation?.let { estado ->
        PreparationLocalLine(PreparationLine(id = "local:${item.id}", externalId = item.externalId, sourceKey = comanda.sourceKey,
            stationId = comanda.stationId, orderNumber = comanda.orderNumber, productName = item.productName, quantity = item.quantity,
            serviceCourse = item.serviceCourse, orderPromotionId = item.orderPromotionId, preparation = estado,
            preparationRevision = item.preparationRevision))
    }

    /** Lo que este aparato guarda de esos productos, sin los avances propios que el SERVIDOR ya rechazó, y los que ya aceptó. */
    private suspend fun guardadas(venueId: String, lineas: List<PreparationLocalLine>): Pair<Map<String, PreparationLocalLine>, Set<String>> {
        val filas = lineas.map { rowKey(venueId, it.base) }.chunked(100).flatMap { cache.preparationSnapshots(venueId, it) }
            .mapNotNull { fila -> runCatching { json.decodeFromString<PreparationLocalLine>(fila.json) }.getOrNull() }
        val estados = filas.flatMap { it.effects }.map { it.intentId }.distinct().chunked(200).flatMap { intents.preparationStatuses(venueId, it) }
        val rechazados = estados.filter { it.status == SyncIntentEntity.STATUS_REJECTED }.map { it.id }.toSet()
        return filas.associate { linea -> linea.base.stableKey to linea.copy(effects = linea.effects.filterNot { it.intentId in rechazados }) } to
            estados.filter { it.status == SyncIntentEntity.STATUS_ACKED }.map { it.id }.toSet()
    }

    /**
     * CAJA, sólo lee: [comanda] con lo CONFIRMADO que este aparato sabe de cada producto. Sin línea guardada se arma con la comanda, sin
     * crearla: aparecería en «Servicio y entregas». Un avance propio que el SERVIDOR ya aceptó cuenta aunque la cuenta no se haya vuelto a
     * leer: su tarea ya terminó y nadie se lo va a mandar a esa pantalla. Lo quitado de la cuenta no va; `null` = no queda nada que mandar.
     */
    suspend fun paraPantalla(comanda: KdsComanda): ComandaTardia? {
        if (comanda.preparationVersion != 1) return ComandaTardia(comanda)
        val recibos = cache.recibosPorProducto(comanda.venueId, folio = comanda.sourceKey)
        val (suyas, aceptados) = guardadas(comanda.venueId, comanda.items.mapNotNull { lineaDe(comanda, it) })
        val porReenviar = mutableListOf<Pair<Int, PreparationPeerProgress>>()
        val items = comanda.items.mapNotNull { item ->
            val original = lineaDe(comanda, item) ?: return@mapNotNull item
            val llave = original.base.stableKey
            val deOtros = recibos[llave].orEmpty()
            val linea = conciliar(suyas[llave] ?: original, deOtros)
            if (linea.base.removedAt != null) return@mapNotNull null
            val confirmados = aceptados + deOtros.filter { it.phase == "ACKED" }.map { it.intentId }
            // El SERVIDOR sólo acepta un avance sobre el anterior: confirmado uno, lo están los que le preceden, aunque el de otra caja no haya
            // avisado cómo acabó (Codex código r3 #1). El último confirmado al que se llega sin saltos.
            val efectos = linea.effects.filter { it.expectedRevision >= linea.base.preparationRevision }
            val confirmada = efectos.indices.reversed().filter { efectos[it].intentId in confirmados }
                .firstNotNullOfOrNull { runCatching { linea.copy(effects = efectos.take(it + 1)).projected() }.getOrNull() } ?: linea.base
            // También el rechazado: la vez anterior pudo llegarle el avance y cortarse antes de la comanda (Codex código r2 #3).
            deOtros.forEach { recibo ->
                val revision = recibo.items.first { it.stableKey == llave }.expectedRevision
                if (revision >= confirmada.preparationRevision) porReenviar += revision to recibo
            }
            item.copy(quantity = confirmada.quantity, preparation = confirmada.preparation, preparationRevision = confirmada.preparationRevision)
        }
        if (items.isEmpty()) return null
        return ComandaTardia(comanda.copy(items = items), porReenviar.sortedBy { it.first }.map { it.second }.distinctBy { it.deliveryId })
    }

    /**
     * PANTALLA: guarda el estado que trae una comanda tardía ANTES de guardar la comanda y de acusar. Gana lo confirmado de revisión más
     * alta, con la identidad que ya tenía aquí; encima, lo que esta cocina ya hizo y los avances que llegaron antes ([conciliar]). Sólo
     * estado: no encola nada para el SERVIDOR ni crea otra hoja «LIBERAR». Regresa la comanda con lo CONFIRMADO de cada producto (nunca con
     * los avances ya sumados: el tablero la mezcla como confirmada), sin lo que aquí ya se sabe quitado de la cuenta; `null` = se quitó
     * todo. Lanza si no se pudo guardar.
     */
    suspend fun recibirDeLaCaja(comanda: KdsComanda): KdsComanda? = mutex.withLock {
        atomic {
            val venueId = comanda.venueId
            val suyas = comanda.items.map { item -> requireNotNull(lineaDe(comanda, item)) { "La comanda necesita estados por producto" }.base }
            require(suyas.all { it.externalId != null && it.preparation.validFor(it.quantity) }) { "La comanda necesita identificadores y estados por producto" }
            val recibos = cache.recibosPorProducto(venueId, folio = comanda.sourceKey)
            val (mias, _) = guardadas(venueId, suyas.map { PreparationLocalLine(it) })
            val lineas = suyas.map { suya ->
                val mia = mias[suya.stableKey]
                val base = when {
                    mia == null -> suya
                    suya.preparationRevision <= mia.base.preparationRevision -> mia.base
                    else -> mia.base.copy(quantity = suya.quantity, preparation = suya.preparation, preparationRevision = suya.preparationRevision)
                }
                conciliar(PreparationLocalLine(base, mia?.effects.orEmpty().filter { it.expectedRevision >= base.preparationRevision }),
                    recibos[suya.stableKey].orEmpty())
            }
            cache.upsertAll(lineas.map { cached(venueId, it) })
            val items = comanda.items.zip(lineas).filter { (_, linea) -> linea.base.removedAt == null }.map { (item, linea) ->
                item.copy(quantity = linea.base.quantity, preparation = linea.base.preparation, preparationRevision = linea.base.preparationRevision)
            }
            comanda.copy(items = items).takeIf { items.isNotEmpty() }
        }
    }

    suspend fun pendingKeys(venueId: String, lines: List<PreparationLine>): Set<String> = lines.chunked(100).flatMap { rows ->
        cache.preparationSnapshots(venueId, rows.map { rowKey(venueId, it) }).mapNotNull { record ->
            runCatching { json.decodeFromString<PreparationLocalLine>(record.json) }.getOrNull()
                ?.takeIf { it.effects.isNotEmpty() }?.base?.stableKey
        }
    }.toSet()

    /**
     * hz:6ee38407:D2 #6: filas cuyo «Terminar comanda» va al SERVIDOR. Vive aquí, en el repositorio de todo el aparato, para que
     * ningún avance de esas filas se guarde mientras tanto, salga del tablero o de «Servicio y entregas» (se reproduciría encima).
     * Por clave estable y por id: las dos pantallas arman la misma fila.
     */
    private val terminando: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private fun clavesDe(lines: List<PreparationLine>) = lines.flatMap { listOf(it.stableKey, it.id) }.toSet()

    /** Bajo el mismo candado que [act]: o no hay avances por sincronizar ni otro «Terminar» y queda apartada, o `false`. */
    suspend fun apartarParaTerminar(venueId: String, lines: List<PreparationLine>): Boolean = mutex.withLock {
        val claves = clavesDe(lines)
        if (claves.any { it in terminando } || pendingKeys(venueId, lines).isNotEmpty()) return@withLock false
        terminando.addAll(claves)
        true
    }

    /** Sin suspender: se llama en el `finally` de cada salida, también si cancelaron la corrutina. */
    fun soltarTerminar(lines: List<PreparationLine>) { terminando.removeAll(clavesDe(lines)) }

    suspend fun pending(venueId: String, line: PreparationLine): Boolean {
        val saved = cache.get(rowKey(venueId, line)) ?: return false
        return runCatching { json.decodeFromString<PreparationLocalLine>(saved.json).effects.isNotEmpty() }.getOrDefault(false)
    }

    /** Always enqueue, even online: same permission, CAS and replay contract in both modes. */
    suspend fun act(venueId: String, selected: List<PreparationLine>, action: PreparationAction,
        quantity: Int, from: PreparationState? = null, reason: String? = null,
        /** D17: la cocina que libera desde su pantalla ya lo está viendo: sin el papel «LIBERAR» de la caja. */
        withPaper: Boolean = true,
        /** D17: la acción sale de la pantalla de cocina (su permiso de «Liberar» depende del interruptor del negocio). */
        fromKitchen: Boolean = false,
        /** hz:9a3fa1e1:D2: la mesa o el nombre de la cuenta (sólo la sabe la pantalla de la mesa) y su nota, para la hoja «LIBERAR». */
        letrero: com.avoqado.pos.core.domain.printing.LetreroDeCocina? = null): List<PreparationLine> {
        val actor = storage.userId?.takeIf { it.isNotBlank() } ?: error("Inicia sesión antes de cambiar la preparación.")
        fun checkOrigin() {
            check(storage.userId == actor && storage.venueId == venueId) { "Cambió la sesión o la sucursal. Revisa el producto antes de continuar." }
            check(negotiated(venueId)) { "Conecta para confirmar que esta sucursal admite preparación por producto." }
            check(!action.priority || _capabilities.value.urgencyVersion == 1) { "Conecta y actualiza para confirmar que esta sucursal admite urgencias." }
            check(if (fromKitchen) canFromKitchen(action) else can(action)) { "Tu rol no permite ${action.label.lowercase()}" }
        }
        checkOrigin()
        suspend fun una(selected: List<PreparationLine>): List<PreparationLine> {
            checkOrigin()
            require(selected.size in 1..100 && selected.map { it.stableKey }.distinct().size == selected.size)
            check(clavesDe(selected).none { it in terminando }) { TextosDeCocina.TERMINANDO }
            val orders = selected.map { it.orderId }.distinct()
            require(orders.size == 1) { "Selecciona productos de una misma cuenta" }
            val localOrderRefs = selected.mapNotNull { it.localOrderId }.distinct()
            require(localOrderRefs.size <= 1) { "Selecciona productos de una misma cuenta" }
            if (!action.priority && action != PreparationAction.START && action != PreparationAction.READY) {
                val groups = selected.groupBy { it.orderItemId ?: it.externalId ?: it.id }
                check(groups.values.all { rows -> rows.size == rows.first().stationCount }) { "Carga todas las estaciones del producto antes de continuar" }
            }
            validateDraftOrigins(venueId, selected)
            checkOrigin()
            val id = UUID.randomUUID().toString()
            val guardadas = selected.map { row ->
                cache.get(rowKey(venueId, row))?.let { json.decodeFromString<PreparationLocalLine>(it.json) } ?: PreparationLocalLine(row)
            }
            // QA del conjunto 2 (21-nov): la caja y esta pantalla tocaron a la vez el mismo «Liberar»; el de la caja llegó por el WiFi un
            // instante antes. Si lo pedido ya está hecho igual en todas las filas, termina en silencio (sin aviso y sin mandar nada).
            val yaHechas = guardadas.map { it.projected() }
            if (selected.indices.all { mismoAvanceYaHecho(selected[it], yaHechas[it], action, quantity, from) }) return yaHechas
            val snapshots = selected.mapIndexed { index, row ->
                val saved = guardadas[index]
                check(saved.effects.size < 20) { "Hay 20 acciones de este producto por sincronizar. Conecta antes de continuar." }
                val projected = saved.projected()
                check(projected.preparationRevision == row.preparationRevision) { "Este producto cambió. Actualiza su estado." }
                row.preparation.move(action, quantity, from, reason, id)
                saved.copy(effects = saved.effects + PreparationEffect(id, row.preparationRevision, action, quantity, from, reason))
            }
            val payload = buildJsonObject {
                orders.single()?.let { put("orderId", it) }
                localOrderRefs.singleOrNull()?.let { put("localOrderId", it) }
                selected.first().sourceKey?.let { put("sourceKey", it) }
                put("action", action.name)
                // D17 (Codex r5 #4): el SERVIDOR revisa el interruptor de la cocina para TODO «Liberar» que salió de su pantalla,
                // también si quien lo tocó es gerente.
                if (fromKitchen && action == PreparationAction.RELEASE) put("origen", "COCINA")
                reason?.let { put("reason", it) }
                putJsonArray("items") { selected.forEach { row -> add(buildJsonObject {
                    if (row.id.startsWith("local:")) {
                        put("externalId", row.externalId ?: error("Falta el identificador del producto"))
                        put("sourceKey", row.sourceKey ?: error("Falta el folio"))
                        put("stationId", row.stationId?.let(::JsonPrimitive) ?: JsonNull)
                    } else put("id", row.id)
                    put("expectedRevision", row.preparationRevision)
                    put("quantity", quantity)
                    from?.let { put("from", it.name) }
                }) } }
            }
            validateDraftOrigins(venueId, selected)
            checkOrigin()
            val frozen = selected.first().draftRoundKey?.let { round ->
                val order = selected.first().orderId ?: return@let null
                draftStore?.load(venueId, order)?.preparationRouting?.get(round)
            }
            val job = delivery?.makeJob(venueId, actor, id, selected, action, quantity, from, reason, frozen, withPaper, letrero)
            checkOrigin()
            outbox.enqueue(venueId, SyncIntentTypes.KDS_ITEM_PROGRESS, payload, id = id,
                preparationSnapshots = snapshots.map { cached(venueId, it) } + listOfNotNull(job), expectedActorStaffId = actor)
            return snapshots.map { it.projected() }
        }
        // hz:f9598584:D1 (Codex r2 #2): una acción sobre dos rondas por sincronizar («Enviar urgente») sale por separado, todo o nada aquí.
        // Junta, si el SERVIDOR rechazaba una ronda, el producto bueno de la otra se quedaba esperando un avance que nunca llegaba.
        // hz:fb02e3e1:D8: la cola se despierta con la transacción ya cerrada, también si la pantalla se cerró justo al guardar
        // (`NonCancellable`: a quien se cancela, Room le contesta sin esperar el cierre).
        val updated = try {
            mutex.withLock { withContext(NonCancellable) { atomic { selected.groupBy { it.rondaPorSincronizar }.values.flatMap { una(it) } } } }
        } finally { outbox.despertar(venueId) }
        delivery?.wake(venueId)
        return updated
    }
}

/** hz:9a3fa1e1:D1: 7 días, lo mismo que dura un intent ya confirmado en la cola. */
private const val GUARDADO_VIEJO_MS = 7L * 24 * 60 * 60 * 1_000

/** Ids y renglones de los productos de esos avances ([KitchenPreparationRepository.act]). Uno ilegible lanza: sin certeza no se borra nada. */
internal fun productosDe(avances: List<String>): List<String> = avances.flatMap { avance ->
    Json.parseToJsonElement(avance).jsonObject.getValue("items").jsonArray.flatMap { producto ->
        listOf("id", "externalId").mapNotNull { producto.jsonObject[it]?.jsonPrimitive?.contentOrNull }
    }
}.distinct()

private class PreparationRequestException(val status: Int, message: String) : RuntimeException(message)
