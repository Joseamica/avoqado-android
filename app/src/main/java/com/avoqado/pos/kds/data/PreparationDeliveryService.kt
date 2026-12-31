package com.avoqado.pos.kds.data

import com.avoqado.pos.core.data.lan.ClienteDeComandas
import com.avoqado.pos.core.data.lan.TransporteLan
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.AvoqadoDatabase
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.core.data.local.database.SyncIntentEntity
import com.avoqado.pos.core.domain.printing.encolarMarcas
import com.avoqado.pos.kds.domain.*
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.data.ReintentoDeComanda
import com.avoqado.pos.printing.data.TrabajoPendiente
import com.avoqado.pos.printing.routing.KitchenDeliveryPolicy
import com.avoqado.pos.printing.routing.PrintConfigRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

/** Separate from financial replay: durable peer receipts and selected release paper share the originating intent. */
@Singleton
class PreparationDeliveryService @Inject constructor(
    private val database: AvoqadoDatabase, private val storage: SecureStorage,
    private val transport: TransporteLan, private val printer: ReintentoDeComanda,
    private val configRepository: PrintConfigRepository,
    private val client: ClienteDeComandas,
    private val roles: com.avoqado.pos.core.domain.RoleManager,
    /**
     * D16 de Flautas: qué estaciones tienen pantalla de cocina HOY según el servidor (D6) y si la caja está conectada (la misma
     * bandera con la que la cola decide si manda). Hilt y el inyector de escritorio SIEMPRE las inyectan; sin ellas (pruebas
     * viejas) no se espera el «sí» del servidor ni se calla nada: el lado seguro.
     */
    private val pantallas: EstadoDePantallasDeCocina? = null,
    private val conexion: com.avoqado.pos.core.util.ConnectivityMonitor? = null,
    /** D16: su ACK/REJECT despierta a la liberación que lo espera (opción B′: sin temporizador propio). */
    private val outbox: com.avoqado.pos.core.data.sync.SyncOutbox? = null,
) {
    private val json = PreparationPeerProtocol.json
    private val cache get() = database.cachedPayloadDao()
    /** Las pruebas la reemplazan (la real necesita la transacción de Room). */
    internal var persistence = PreparationPeerPersistence(database)
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal fun useScopeForTest(testScope: CoroutineScope) { check(clock == null); scope = testScope }
    private val mutex = Mutex()
    private var clock: Job? = null
    @Volatile private var venue: String? = null
    private var cursor = ""
    private var receiverVenue: String? = null
    private var receiverUrgencyVersion = 0
    @Volatile private var wakeRequested = false
    /**
     * D16: las liberaciones que esperan el «sí» del servidor (id del intent → [nanoTime] de cuando esta app la vio esperar).
     * Cada pasada las revisa PRIMERO, por su llave (Codex r1 #2): el cursor de 50 no las deja atrás. Las despierta el ACK o el
     * REJECT de su intent; sin él, el reloj de 30 s las decide al vencer el tope. Sin temporizador propio (Codex r2 #3 y #4).
     */
    private val enEspera = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** Reloj monotónico del tope; las pruebas lo adelantan. */
    internal var nanoTime: () -> Long = System::nanoTime
    /** Para las pruebas: ¿la tarea está inscrita esperando el «sí»? */
    internal fun estaEnEspera(intentId: String) = enEspera.containsKey(intentId)
    private data class Display(val venueId: String?, val keys: Set<String>, val notas: Map<String, String?> = emptyMap())
    @Volatile private var display = Display(null, emptySet())
    /** [notas]: la de su cuenta, de los productos que la llevan. */
    fun setDisplayedKeys(venueId: String?, keys: Set<String>, notas: Map<String, String?> = emptyMap()) { display = Display(venueId, keys.toSet(), notas) }
    private val _changes = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val changes = _changes.asSharedFlow()
    private val _notice = MutableStateFlow<String?>(null)
    val notice = _notice.asStateFlow()
    /**
     * D16 (prueba del conjunto, 20-nov): cada aviso de una tarea o de un avance recibido sale UNA vez por sesión del servicio
     * (se olvida en `stop()`: al volver a abrir la app sale otra vez una vez) y, si nadie lo cambió, se quita solo a los
     * [VIGENCIA_DEL_AVISO_MS]. Antes cada pasada lo volvía a publicar y la hoja de OTRA mesa lo enseñaba minutos después.
     */
    private val avisados = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var publicado: Pair<String, Long>? = null
    private fun avisar(llave: String, texto: String) {
        if (!avisados.add("$llave|$texto")) return
        _notice.value = texto
        publicado = texto to nanoTime()
    }

    @Synchronized fun start(venueId: String) {
        if (storage.venueId != venueId || storage.userId.isNullOrBlank()) return
        if (venue != venueId) { stop(); venue = venueId; cursor = "" }
        if (clock?.isActive == true) return
        clock = scope.launch {
            // hz:74e85c6b:D2: los recibos de otros aparatos nunca se limpiaban. Lo peor de no poder es que sigan ahí.
            try { cache.purgarRecibos(venueId, prefijoDeRecibos(venueId), System.currentTimeMillis() - RECIBOS_VIEJOS_MS) }
            catch (e: CancellationException) { throw e } catch (_: Exception) { }
            // D16: hijo del reloj, así `stop()` lo apaga con él (nada de la sucursal anterior despierta a la nueva). Se suscribe
            // ANTES de la primera pasada (UNDISPATCHED): un ACK de esa pasada no se pierde.
            outbox?.let { cola -> launch(start = CoroutineStart.UNDISPATCHED) { cola.acks.collect { ack ->
                if ((ack.status == SyncIntentEntity.STATUS_ACKED || ack.status == SyncIntentEntity.STATUS_REJECTED) &&
                    enEspera.containsKey(ack.id) && current(venueId)) wake(venueId)
            } } }
            while (isActive) {
                try { pass(venueId) } catch (e: CancellationException) { throw e }
                catch (_: Exception) { _notice.value = "Hay avances de cocina guardados que necesitan revisión." }
                delay(30_000)
            }
        }
    }
    @Synchronized fun stop() {
        clock?.cancel(); clock = null; venue = null; cursor = ""; receiverVenue = null; enEspera.clear(); avisados.clear(); publicado = null
        transport.desactivarPreparacion(); _notice.value = null
        display = Display(null, emptySet())
    }
    fun wake(venueId: String) { start(venueId); wakeRequested = true; scope.launch { pass(venueId) } }
    private fun current(v: String) = venue == v && storage.venueId == v && !storage.userId.isNullOrBlank()

    suspend fun paperPage(v: String, after: String? = null): PreparationPaperPage {
        check(current(v)) { "Cambió la sucursal" }
        val prefix = "preparation:$v:delivery:"
        val total = cache.preparationPaperCount(v, prefix)
        val records = cache.preparationPaperPage(v, prefix, after.orEmpty())
        val visible = records.take(20)
        val issues = visible.map { record ->
            val job = json.decodeFromString<PreparationDeliveryJob>(record.json)
            PreparationPaperIssue(job.intentId, job.orderNumber ?: job.paper?.orderNumber.orEmpty(), job.paperState,
                job.message ?: if (job.paperState == "PRINTING") "Imprimiendo la liberación" else "Liberación guardada para enviar a cocina",
                job.paperState in setOf("FAILED", "UNCERTAIN", "REVIEW") && job.paper != null && job.phase != "REJECTED" &&
                    !(job.paperState == "REVIEW" && job.urgencyNeedsScreen == true))
        }
        return PreparationPaperPage(issues, total, records.size > 20, visible.lastOrNull()?.cacheKey)
    }
    suspend fun resolvePaper(v: String, intentId: String, reprint: Boolean) {
        val actor = storage.userId ?: error("Inicia sesión antes de continuar")
        check(current(v) && PreparationAction.RELEASE.permissions.all { roles.hasVenuePermission(it) }) { "Tu rol no permite resolver la liberación" }
        // hz:fb02e3e1:D5: la persona pudo corregir la impresora en el panel antes de tocar «Reimprimir». Con tope; sin red queda la guardada.
        if (reprint) configRepository.refreshConTope(v)
        mutex.lock()
        try {
            check(current(v) && storage.userId == actor && PreparationAction.RELEASE.permissions.all { roles.hasVenuePermission(it) }) { "Cambió la sesión o tu acceso a la liberación" }
            val row = cache.get("preparation:$v:delivery:$intentId") ?: error("Este envío ya cambió. Actualiza la lista.")
            val job = json.decodeFromString<PreparationDeliveryJob>(row.json)
            check(job.venueId == v && job.intentId == intentId && job.deviceId == transport.deviceId)
            check(job.paperState in setOf("FAILED", "UNCERTAIN", "REVIEW")) { "Espera a que termine el envío antes de resolverlo" }
            val origin = database.syncIntentDao().preparationStatuses(v, listOf(intentId)).singleOrNull()
            // hz:74e85c6b:D2: sin el intent (se limpió o se marcó resuelto) sólo se puede dar por visto; si no, el aviso no se quitaba nunca.
            check(origin != null || !reprint) { "No se pudo confirmar la acción original. Lo guardado se conserva." }
            check(origin == null || origin.type == "KDS_ITEM_PROGRESS" && origin.staffId == job.staffId) { "El envío no corresponde a la acción original" }
            check(!reprint || job.paper != null && !(job.paperState == "REVIEW" && job.urgencyNeedsScreen == true)) { "Este aviso no necesita otro ticket. Avisa a cocina y confirma." }
            check(!reprint || origin?.status != SyncIntentEntity.STATUS_REJECTED && job.phase != "REJECTED") { "Esta acción no fue aceptada. Avisa a cocina." }
            check(current(v) && storage.userId == actor && PreparationAction.RELEASE.permissions.all { roles.hasVenuePermission(it) }) { "Cambió la sesión o tu acceso a la liberación" }
            val resolved = if (reprint) job.copy(paperState = "QUEUED", manualPaper = true, resolvedByStaffId = actor, message = null, esperaPantalla = false)
                else job.copy(paperState = "CONFIRMED", resolvedByStaffId = actor, message = null, esperaPantalla = false)
            save(row, resolved)
        } finally { mutex.unlock() }
        if (current(v)) wake(v)
    }

    suspend fun makeJob(venueId: String, actor: String, intentId: String, selected: List<PreparationLine>,
        action: PreparationAction, quantity: Int, from: PreparationState?, reason: String?,
        frozen: com.avoqado.pos.printing.routing.PrintConfig? = null, withPaper: Boolean = true,
        letrero: com.avoqado.pos.core.domain.printing.LetreroDeCocina? = null): CachedPayloadEntity {
        val config = frozen ?: configRepository.savedConfig(venueId)
        val job = preparationDeliveryJob(venueId, actor, transport.deviceId, intentId, selected, action, quantity, from, reason, config, withPaper, letrero)
        return CachedPayloadEntity("preparation:$venueId:delivery:$intentId", venueId,
            json.encodeToString(PreparationDeliveryJob.serializer(), job), System.currentTimeMillis())
    }

    private suspend fun attach(v: String): Boolean {
        val cap = cache.get("preparation_capabilities:$v")?.takeIf { it.venueId == v }
            ?.let { runCatching { json.decodeFromString<PreparationCapabilities>(it.json) }.getOrNull() }
        if (!current(v) || cap?.version != 1 || !cap.enabled) {
            // D16 (Codex r2 #4): una pasada de una sucursal que ya no es la actual sólo apaga SU receptor, nunca el de la nueva.
            if (receiverVenue != null && (receiverVenue == v || current(v))) { transport.desactivarPreparacion(); receiverVenue = null }
            return false
        }
        if (receiverVenue != v || receiverUrgencyVersion != cap.urgencyVersion) {
            transport.activarPreparacion(receiver = { command ->
                // D16 (2.ª pasada con aparatos, A2): el WiFi del local puede devolverle a este aparato SU PROPIO avance (el D3 se
                // anuncia también a sí mismo). Ya está aplicado aquí: se toma como recibido, sin tocar nada y sin aviso.
                if (command.deviceId == transport.deviceId) true
                else if (!current(v) || command.venueId != v || command.version == 2 && cap.urgencyVersion != 1) false else try {
                    // D16 (3.ª pasada) y hz:74e85c6b:D2: un producto que este aparato no tiene cargado no es un desacuerdo: queda recibido
                    // y guardado, sin aviso, y se aplica cuando llegue su comanda. Sólo se avisa y se repinta si algo de AQUÍ cambió.
                    if (persistence.receive(command) > 0) {
                        if (command.phase == "REJECTED") avisar("recibo:${command.deliveryId}",
                            "Una acción de otro aparato no fue aceptada. Revisa el producto con cocina antes de continuar.")
                        _changes.tryEmit(v)
                    }
                    current(v)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    // D16 (conjunto, punto 3): la causa no se veía en ningún lado; queda en el log del aparato.
                    android.util.Log.w("PreparacionPorWifi", "No se aplicó ${command.action} ${command.phase} ${command.deliveryId} " +
                        "de ${command.deviceId}: ${e.message}")
                    avisar("recibo:${command.deliveryId}:${command.phase}", "Un avance de otro aparato no coincide. Actualiza los productos de cocina.")
                    false
                }
            }, display = { command ->
                val shown = display
                // hz:74e85c6b:D2 (Codex código r1 #1): con la tarjeta a la vista Y el avance ya puesto en ella.
                val loEnsena = shown.venueId == command.venueId && command.items.all { it.stableKey in shown.keys } &&
                    try { persistence.aplicado(command) } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
                if (loEnsena) command.items.mapNotNull { it.stationId }.toSet() else emptySet()
            }, urgencyVersion = cap.urgencyVersion, nota = { command ->
                val shown = display
                shown.venueId == command.venueId && command.items.all { com.avoqado.pos.kds.domain.notaPorWifi(shown.notas[it.stableKey]) == command.nota }
            })
            receiverVenue = v
            receiverUrgencyVersion = cap.urgencyVersion
        }
        return true
    }

    suspend fun pass(v: String) {
        if (!mutex.tryLock()) return
        try {
            publicado?.let { (texto, desde) ->
                if (_notice.value == texto && (nanoTime() - desde) / 1_000_000 >= VIGENCIA_DEL_AVISO_MS) { _notice.value = null; publicado = null }
            }
            wakeRequested = false
            if (!attach(v)) return
            val prefix = "preparation:$v:delivery:"
            // D16: primero las que esperan el «sí» del servidor, por su llave (una que ya no existe se olvida).
            val waiting = enEspera.keys.toList().mapNotNull { id ->
                cache.get(prefix + id)?.takeIf { it.venueId == v } ?: run { enEspera.remove(id); null }
            }
            val rows = cache.preparationDeliveries(v, prefix, cursor)
            val statuses = database.syncIntentDao().preparationStatuses(v, (waiting + rows).map {
                it.cacheKey.removePrefix(prefix)
            }.distinct()).associateBy { it.id }
            val deadline = System.nanoTime() + 30_000_000_000L
            var processed = 0
            suspend fun one(row: CachedPayloadEntity) {
                try {
                    val job = json.decodeFromString<PreparationDeliveryJob>(row.json)
                    check(job.venueId == v && row.cacheKey == "preparation:$v:delivery:${job.intentId}" && job.deviceId == transport.deviceId)
                    val origin = statuses[job.intentId]
                    // D16: una liberación todavía en cola cuyo intent ya no existe. Sin evidencia de ACK (Codex r3 #1: alguien tocó
                    // «Marcar resuelta» sobre su rechazo) se cancela SIN papel y se avisa; nunca espera ni imprime un «LIBERAR» que
                    // el servidor pudo rechazar. Con evidencia de ACK (una pasada lo vio y luego se limpió el intent), sigue su camino.
                    val orphan = origin == null && job.paperState == "QUEUED" && job.paper != null
                    if (orphan && job.phase != "ACKED" && !job.manualPaper) { cancelWithoutIntent(row, job); return }
                    // Codex r4 #4: ya cancelada así; cada pasada vuelve a decir su aviso (sobrevive a un cierre de la app), como las
                    // tareas sin intent de siempre.
                    if (origin == null && job.paperState == "CANCELLED" && job.message == AVISO_LIBERACION_SIN_CONFIRMAR) {
                        avisar(job.intentId, AVISO_LIBERACION_SIN_CONFIRMAR); return
                    }
                    // hz:74e85c6b:D2: sin intent, pero esta tarea ya vio cómo acabó: sigue hasta decírselo a quien lo guardó.
                    check(orphan || origin == null && job.phase != "ACTION" ||
                        origin != null && origin.type == "KDS_ITEM_PROGRESS" && origin.staffId == job.staffId) {
                        "No se pudo confirmar la acción original. Lo guardado se conserva."
                    }
                    deliver(row, job, origin)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { avisar(row.cacheKey, e.message ?: "Hay un avance de cocina que necesita revisión.") }
            }
            for (row in waiting) { if (!current(v)) return; one(row) }
            val seen = waiting.map { it.cacheKey }.toSet()
            for (row in rows) {
                if (!current(v)) return
                if (System.nanoTime() >= deadline) break
                cursor = row.cacheKey; processed++
                if (row.cacheKey !in seen) one(row)
            }
            if (processed == rows.size && rows.size < 50) cursor = ""
        } finally {
            mutex.unlock()
            if (wakeRequested) venue?.let { next -> scope.launch { pass(next) } }
        }
    }

    private suspend fun save(row: CachedPayloadEntity, job: PreparationDeliveryJob) {
        val encoded = json.encodeToString(PreparationDeliveryJob.serializer(), job)
        if (encoded == row.json) return
        cache.upsert(row.copy(json = encoded))
        _changes.tryEmit(job.venueId)
    }
    private suspend fun deliver(row: CachedPayloadEntity, original: PreparationDeliveryJob, origin: SyncIntentEntity?) {
        var waitingNow = false
        var job = original.copy(phase = when (origin?.status) {
            SyncIntentEntity.STATUS_ACKED -> "ACKED"
            SyncIntentEntity.STATUS_REJECTED -> "REJECTED"
            // Sin intent vale lo que esta tarea ya había visto: confirmado y después limpiado (D16), o rechazado y marcado resuelto (hz:74e85c6b:D2).
            // Que falte no prueba ninguno de los dos.
            else -> if (origin == null) original.phase else "ACTION"
        })
        if (job.paperState == "PRINTING") job = job.copy(paperState = "UNCERTAIN",
            message = "La app se cerró durante la impresión. Revisa el ticket antes de repetirlo.")
        if (origin?.status == SyncIntentEntity.STATUS_REJECTED) job = job.copy(
            paperState = if (job.paperState == "QUEUED") "CANCELLED" else job.paperState,
            // Conjunto, punto 1: el texto del servidor ya trae su punto final («…Revisa su estado.»): sin «..».
            message = "La preparación no fue aceptada: ${origin.message?.trim()?.trimEnd('.')?.takeIf { it.isNotBlank() } ?: "revisa la cola"}. Avisa a cocina.",
            esperaPantalla = false)
        save(row, job)
        val peers = transport.peers.value.filter { it.preparationVersion == 1 }.sortedBy { it.deviceId }
        // hz:74e85c6b:D2 (Codex código r3 #6): a los 7 días ya nadie guarda su recibo. Ni se le manda a nadie, ni se espera a quien ya no está.
        val vencida = System.currentTimeMillis() - job.createdAtMillis >= RECIBOS_VIEJOS_MS
        val sends = if (vencida) emptyList() else
            job.commands.flatMap { command -> peers.filter { command.version == 1 || it.urgencyVersion == 1 }.map { command to it } }
        // A pass has a bounded socket budget. Every successful receipt is saved immediately; repeats are idempotent.
        withTimeoutOrNull(8_000) {
            val start = if (sends.isEmpty()) 0 else job.sendCursor.mod(sends.size)
            for (offset in sends.indices) {
                val index = (start + offset).mod(sends.size)
                val (command, peer) = sends[index]
                if (!current(job.venueId)) return@withTimeoutOrNull
                val key = "${peer.deviceId}|${command.deliveryId}"
                job = job.copy(sendCursor = (index + 1).mod(sends.size))
                val faltaQueLoEnsene = job.urgencyNeedsScreen == true ||
                    job.esperaPantalla && job.paper?.planes.orEmpty().any { it.stationId == command.items.first().stationId }
                if (job.receipts[key] == job.phase && (!faltaQueLoEnsene || command.deliveryId in job.screenReceipts)) continue
                // hz:74e85c6b:D2 (Codex código r1 #2): ese aparato lo puede guardar y perderse su respuesta. Queda anotado ANTES de mandárselo:
                // aunque se apague, después hay que decirle cómo acabó. Si lo primero que recibe ya es el final, no hay nada que corregirle.
                if (job.phase == "ACTION" && key !in job.receipts) { job = job.copy(receipts = job.receipts + (key to ENVIADO)); save(row, job) }
                val wire = command.copy(phase = job.phase)
                val ack = client.enviar(peer, json.encodeToString(PreparationPeerProgress.serializer(), wire))
                if (PreparationPeerProtocol.acknowledged(ack, wire)) {
                    job = job.copy(receipts = job.receipts + (key to job.phase),
                        screenReceipts = if (PreparationPeerProtocol.displayed(ack, wire)) job.screenReceipts + command.deliveryId else job.screenReceipts,
                        conNota = if (PreparationPeerProtocol.ensenaLaNota(ack, wire)) job.conNota + command.deliveryId else job.conNota)
                }
                save(row, job)
            }
        }
        if (!current(job.venueId)) return
        // hz:74e85c6b:D2: no había en qué imprimirla. Ya no queda nada por revisar si su pantalla la enseña o, de vuelta el internet, si el
        // SERVIDOR la tiene y esa estación es pantalla (la regla de D16): la cocina pudo terminarla antes de que se le volviera a mandar.
        // Cuentan sólo las estaciones que no tuvieron en qué: la hoja de las demás ya salió (Codex código r1 #5).
        if (job.esperaPantalla) {
            val planes = job.paper?.planes.orEmpty()
            val lasEnsenan = planes.isNotEmpty() && planes.all { plan ->
                val suyos = job.commands.filter { it.items.first().stationId == plan.stationId }
                suyos.isNotEmpty() && suyos.all { it.deliveryId in job.screenReceipts }
            }
            if (lasEnsenan || job.phase == "ACKED" && pantallasDelServidor(planes, planes.mapNotNull { it.stationId }))
                job = job.copy(paperState = "DONE", message = null, esperaPantalla = false)
        }
        if (job.phase != "REJECTED" && job.paperState == "QUEUED" && job.paper != null) {
            // D16 (Codex r3 #3): se inscribe ANTES de releer el estado. Un ACK/REJECT que cae después de la relectura encuentra
            // la tarea inscrita y la despierta; uno que cae antes se ve en la relectura. Si al final no espera, se borra.
            if (origin != null) enEspera.putIfAbsent(job.intentId, nanoTime())
            val latestOrigin = database.syncIntentDao().preparationStatuses(job.venueId, listOf(job.intentId)).singleOrNull()
            // Rechazada a media pasada: la siguiente pasada (ya, no en 30 s) la cancela con su rechazo.
            if (latestOrigin?.status == SyncIntentEntity.STATUS_REJECTED) { wakeRequested = true; return }
            // Codex r4 #1: el intent desapareció a media pasada («Marcar resuelta» sobre su rechazo): igual que la huérfana.
            if (latestOrigin == null && job.phase != "ACKED" && !job.manualPaper) { cancelWithoutIntent(row, job); return }
            val work = job.paper!!
            // hz:15ec4b14:D25: con nota, la pantalla que no la enseña (sin actualizar, o con la de antes) no basta: la hoja, que sí la lleva, sale.
            val vistas = if (work.encabezado == null) job.screenReceipts else job.screenReceipts intersect job.conNota
            val acknowledged = job.commands.groupBy { it.items.first().stationId }.filterValues { commands ->
                commands.all { it.deliveryId in vistas }
            }.keys.filterNotNull().toSet()
            val decision = KitchenDeliveryPolicy.decidir(work.planes, work.config, acknowledged)
            // D16 de Flautas: lo único que iría a papel es el respaldo de estaciones que el SERVIDOR confirma como pantalla.
            // «Reimprimir» es un pedido explícito de papel: ni espera ni calla.
            // La urgencia con productos activos sigue pidiendo el acuse de la pantalla por WiFi (Codex r1 #4): ni espera ni calla.
            val soloPantallas = !job.manualPaper && job.urgencyNeedsScreen != true && pantallasDelServidor(decision.aImprimir, decision.respaldo)
            val acked = latestOrigin?.status == SyncIntentEntity.STATUS_ACKED || latestOrigin == null && job.phase == "ACKED"
            if (decision.aImprimir.isEmpty()) { job = job.copy(paperState = "DONE"); save(row, job) }
            // D15 r5 #4 (SERVIDOR): dos cajas liberaron lo mismo casi a la vez; el servidor contestó éxito a las dos y marcó con
            // `yaAplicada` lo que ya estaba hecho. Si TODO venía hecho, otra caja ya liberó e imprimió: sin papel y sin aviso.
            // Una parte (mixto) o un servidor viejo sin el campo: como hoy. «Reimprimir» lo pidió una persona: sale igual.
            else if (acked && !job.manualPaper && todoYaAplicado(latestOrigin?.resultJson)) { job = job.copy(paperState = "DONE", message = null); save(row, job) }
            // D16: el papel se decide cuando el servidor ya tiene la liberación (su pantalla la toma de ahí), no a milisegundos
            // del toque. Mientras tanto la tarea sigue QUEUED, sin papel ni aviso. Sin conexión o pasado el tope, como hoy.
            else if (soloPantallas && !acked && origin != null && esperaElSi(job)) waitingNow = true
            else {
                val photos = cache.preparationSnapshots(job.venueId,
                    job.commands.flatMap { it.items }.map { "preparation:${job.venueId}:${it.stableKey}" }).associateBy { it.cacheKey }
                val safe = job.commands.isNotEmpty() && job.commands.all { command -> command.items.all { item ->
                    val local = photos["preparation:${job.venueId}:${item.stableKey}"]?.let {
                        runCatching { json.decodeFromString<PreparationLocalLine>(it.json).projected() }.getOrNull()
                    }
                    local != null && local.preparationRevision == item.expectedRevision + 1 &&
                        local.preparation == item.before.move(command.action, command.quantity, command.from, command.reason, command.intentId)
                } } && System.currentTimeMillis() - job.createdAtMillis in 0..120_000
                if (!safe && !job.manualPaper) { job = job.copy(paperState = "REVIEW", message = "Revisa la liberación antes de imprimir: el producto cambió o el envío quedó pendiente."); save(row, job) }
                else {
                    val congelada = KitchenDeliveryPolicy.conRespaldo(work.config, decision.respaldo)
                    // hz:fb02e3e1:D5: «Reimprimir» sale con las impresoras de AHORA, como «Volver a imprimir» de la comanda
                    // (`ComandaDispatcher.reintentar`): con las de cuando se liberó, ponerle una a la estación no servía nunca.
                    val vigente = if (job.manualPaper) configRepository.savedConfig(job.venueId).takeIf { it.stations.isNotEmpty() } else null
                    val pending = work.copy(planes = decision.aImprimir,
                        config = vigente?.let { KitchenDeliveryPolicy.heredarRespaldo(de = congelada, en = it) } ?: congelada)
                    job = job.copy(paper = pending, paperState = "PRINTING"); save(row, job)
                    if (!current(job.venueId)) { save(row, job.copy(paperState = "QUEUED")); return }
                    val result = printer.reintentar(pending, maxIntentos = 1)
                    job = when (result) {
                        EstadoDeComanda.Salio -> job.copy(paperState = "DONE", message = null)
                        is EstadoDeComanda.NoSalio -> {
                            // Nada tronó y lo que no salió es de estaciones «sólo pantalla» sin en qué imprimirlo. La hoja de las demás ya
                            // salió: en el trabajo queda sólo lo que falta (hz:74e85c6b:D2, Codex código r1 #5).
                            val faltaSuPantalla = !job.manualPaper && job.urgencyNeedsScreen != true && result.trabajo == null &&
                                result.saltados.isNotEmpty() && result.saltados.all { it.stationId in decision.respaldo }
                            val delServidor = faltaSuPantalla && pantallasDelServidor(result.saltados, decision.respaldo)
                            when {
                                // D16 (la regla de D6): el servidor ya la tiene y confirma que son pantallas ⇒ nada que avisar ni que revisar.
                                delServidor && acked -> job.copy(paperState = "DONE", message = null)
                                // Todavía no la tiene: se espera su «sí» igual que cuando era lo único que faltaba.
                                delServidor && origin != null && esperaElSi(job) -> {
                                    waitingNow = true
                                    job.copy(paper = pending.copy(planes = result.saltados), paperState = "QUEUED")
                                }
                                else -> {
                                    // hz:fb02e3e1:D5: se guarda lo que FALTA, por plan: lo que tronó y lo que no tuvo en qué imprimirse. Con lo
                                    // saltado sólo por nombre, al salir lo demás se volvía a guardar todo y «Reimprimir» repetía la hoja que ya salió.
                                    val falta = (result.trabajo?.planes.orEmpty() + result.saltados).distinct().ifEmpty { pending.planes }
                                    val causa = result.causa ?: "No salió el ticket de liberación. Avisa a cocina."
                                    job.copy(paper = (result.trabajo ?: pending).copy(planes = falta, saltadas = pending.saltadas),
                                        paperState = "FAILED", esperaPantalla = faltaSuPantalla,
                                        // Esta tarea se la sigue mandando a su pantalla hasta que la enseñe.
                                        message = if (faltaSuPantalla) ReintentoDeComanda.CAUSA_SU_PANTALLA
                                            else if (result.estaciones.isEmpty()) causa else "Falta en ${result.estaciones.joinToString()}. $causa")
                                }
                            }
                        }
                        else -> job.copy(paperState = "UNCERTAIN", message = "Revisa si salió el ticket de liberación.")
                    }
                    save(row, job)
                    avisarPapel(job, pending, decision.respaldo, result)
                }
            }
        }
        if (job.urgencyNeedsScreen == true && job.phase != "REJECTED" && job.paperState in setOf("NONE", "DONE", "REVIEW")) {
            val displayed = job.commands.isNotEmpty() && job.commands.all { it.deliveryId in job.screenReceipts }
            job = if (displayed) job.copy(paperState = if (job.paper == null) "NONE" else "DONE", message = null)
                else job.copy(paperState = "REVIEW", message = "Urgencia guardada. Ninguna pantalla compatible confirmó todos los productos; avisa a cocina.")
        }
        // Al que no contestó sólo falta decirle que se RECHAZÓ (confirmado, lo que guardó está bien): lo pudo guardar horas después de que se hizo.
        val pendingReceipts = !vencida && job.receipts.values.any { it != job.phase && (it != ENVIADO || job.phase == "REJECTED") } ||
            sends.any { (command, peer) -> job.receipts["${peer.deviceId}|${command.deliveryId}"] != job.phase }
        job = job.copy(done = job.phase != "ACTION" && !pendingReceipts && job.paperState in setOf("NONE", "DONE", "CANCELLED", "CONFIRMED"))
        save(row, job)
        if (job.message != null) avisar(job.intentId, job.message!!)
        else if (_notice.value == original.message) _notice.value = null
        if (!waitingNow) enEspera.remove(job.intentId)
    }

    /**
     * hz:nube0000:na45839e: la hoja de RESPALDO que sí salió le avisa al SERVIDOR con el folio y la estación de sus renglones: el historial de
     * cocina dice «En papel». Va DESPUÉS de guardar la tarea, que es la que repetiría la hoja. Salió lo enviado menos lo que tronó y menos lo
     * que se saltó, como en `ComandaDispatcher.cerrarPapelQueSalio`. En una hoja «URGENTE» sólo va lo que estaba en espera.
     */
    private suspend fun avisarPapel(job: PreparationDeliveryJob, hoja: TrabajoPendiente, respaldo: List<String>, resultado: EstadoDeComanda) {
        val salieron = when (resultado) {
            EstadoDeComanda.Salio -> hoja.planes
            is EstadoDeComanda.NoSalio -> hoja.planes.filter { it !in resultado.trabajo?.planes.orEmpty() && it !in resultado.saltados }
            else -> return // no se sabe si salió
        }.mapNotNull { it.stationId }.filter { it in respaldo }
        val marcas = job.commands.flatMap { it.items }.filter { it.stationId in salieron && it.before.HELD > 0 }
            .map { KitchenDeliveryPolicy.MarcaDePapel(it.sourceKey, it.stationId!!, hoja.orderNumber) }
        outbox?.encolarMarcas(job.venueId, marcas.distinct())
    }

    /**
     * D15 r5 #4: ¿cada renglón del ACK (`resultJson.items`) trae `yaAplicada: true`? Sin renglones, sin el campo (servidor viejo)
     * o con un JSON que no se entiende: `false` (se imprime como hoy).
     */
    private fun todoYaAplicado(resultJson: String?): Boolean {
        val items = runCatching {
            json.parseToJsonElement(resultJson ?: return false).jsonObject["items"]?.jsonArray
        }.getOrNull() ?: return false
        return items.isNotEmpty() && items.all { (it as? JsonObject)?.get("yaAplicada")?.jsonPrimitive?.booleanOrNull == true }
    }

    /**
     * D16 (Codex r3 #1 y r4): una liberación automática en cola cuyo intent desapareció sin evidencia de ACK (alguien tocó
     * «Marcar resuelta» sobre su rechazo): `CANCELLED`, SIN papel, con el aviso fijo. «Reimprimir» no entra: lo pidió una
     * persona sobre un intent que no estaba rechazado. No queda `done`: cada pasada vuelve a decir el aviso.
     */
    private suspend fun cancelWithoutIntent(row: CachedPayloadEntity, job: PreparationDeliveryJob) {
        save(row, job.copy(paperState = "CANCELLED", message = AVISO_LIBERACION_SIN_CONFIRMAR))
        enEspera.remove(job.intentId)
        avisar(job.intentId, AVISO_LIBERACION_SIN_CONFIRMAR)
    }

    /**
     * D16: TODOS los [planes] son de estaciones de [respaldo] que el SERVIDOR, en su último sondeo, confirma como pantalla de
     * cocina (D6, `EstadoDePantallasDeCocina`). Por id: un plan sin estación nunca. Sin respuesta del servidor, `false`.
     */
    private fun pantallasDelServidor(planes: List<com.avoqado.pos.printing.routing.TicketPlan>, respaldo: List<String>): Boolean {
        val estado = pantallas ?: return false
        return planes.isNotEmpty() && planes.all { plan -> plan.stationId?.let { it in respaldo && estado.esPantallaDelServidor(it) } == true }
    }

    /**
     * D16: se espera el «sí» sólo con la caja conectada y dentro del tope, contado desde el toque con el reloj de pared (sobrevive
     * a reiniciar la app) Y desde que esta app la vio esperar con el monotónico (un reloj que se atrasa no la alarga).
     */
    private fun esperaElSi(job: PreparationDeliveryJob): Boolean {
        if (conexion?.isFullyConnected != true) return false
        val since = enEspera.getOrPut(job.intentId) { nanoTime() }
        return System.currentTimeMillis() - job.createdAtMillis in 0 until TOPE_DE_LA_ESPERA_MS &&
            (nanoTime() - since) / 1_000_000 < TOPE_DE_LA_ESPERA_MS
    }

    companion object {
        /** D16: el presupuesto de la ronda EN LÍNEA (spec 2026-09-27 §5, H2), el mismo que la ruta del dinero. */
        const val TOPE_DE_LA_ESPERA_MS = com.avoqado.pos.tables.presentation.TableOrderViewModel.PRESUPUESTO_RONDA_MS
        /** D16 (Codex r3 #1): la liberación en cola cuyo intent desapareció sin haberse confirmado. Texto fijo. */
        const val AVISO_LIBERACION_SIN_CONFIRMAR = "No se pudo confirmar la liberación: avisa a cocina"
        /** hz:74e85c6b:D2: en [PreparationDeliveryJob.receipts], el aparato al que se le mandó y no ha contestado. */
        private const val ENVIADO = "ENVIADO"
        /** hz:74e85c6b:D2: 7 días, lo mismo que dura un intent ya confirmado en la cola. */
        private const val RECIBOS_VIEJOS_MS = 7L * 24 * 60 * 60 * 1_000
        /** Conjunto, punto 2: cuánto se queda un aviso publicado antes de quitarse solo (si nadie lo cambió). */
        const val VIGENCIA_DEL_AVISO_MS = 60_000L
    }
}
