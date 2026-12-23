package com.avoqado.pos.inventory.data

import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.model.StockCountItem
import com.avoqado.pos.inventory.waste.data.esperaAntesDeReintentar
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** hz:7dc9092c:D10 — la primera espera tras una respuesta pasajera y su tope (5 s, 10 s, 20 s… 5 min). */
private const val PRIMERA_ESPERA_DEL_CONTEO = 5_000L
private const val TOPE_DE_ESPERA_DEL_CONTEO = 5 * 60_000L

/** Transporte de las cuatro mutaciones que comparten orden por conteo. */
interface InventoryCountTransport {
    suspend fun enviarAvance(
        venueId: String,
        countId: String,
        items: List<StockCountItem>,
        expectedRevision: Int,
    ): RespuestaHttp

    suspend fun enviarFinal(
        venueId: String,
        countId: String,
        items: List<StockCountItem>,
        note: String?,
        expectedRevision: Int,
    ): RespuestaHttp

    suspend fun confirmarConteo(
        venueId: String,
        countId: String,
        expectedRevision: Int,
    ): RespuestaHttp

    suspend fun cancelStockCount(
        venueId: String,
        countId: String,
        expectedRevision: Int,
    ): RespuestaHttp

    // hz:fadcb147:D35 — los mismos envíos con el número del aparato. Por omisión salen sin él.
    suspend fun enviarAvance(
        venueId: String,
        countId: String,
        items: List<StockCountItem>,
        expectedRevision: Int,
        envio: EnvioDeConteo,
    ): RespuestaHttp = enviarAvance(venueId, countId, items, expectedRevision)

    suspend fun enviarFinal(
        venueId: String,
        countId: String,
        items: List<StockCountItem>,
        note: String?,
        expectedRevision: Int,
        envio: EnvioDeConteo,
    ): RespuestaHttp = enviarFinal(venueId, countId, items, note, expectedRevision)

    suspend fun cancelStockCount(
        venueId: String,
        countId: String,
        expectedRevision: Int,
        envio: EnvioDeConteo,
    ): RespuestaHttp = cancelStockCount(venueId, countId, expectedRevision)
}

data class CambioDeSyncDeInventario(
    val venueId: String,
    val countId: String,
    val borrador: BorradorDeConteo?,
    val respuesta: RespuestaHttp? = null,
)

data class ResultadoDeCierreCoordinado(
    val put: RespuestaHttp? = null,
    val confirm: RespuestaHttp? = null,
    val completado: Boolean = false,
) {
    val ultimaRespuesta: RespuestaHttp? get() = confirm ?: put
}

data class ResultadoDeAvanceCoordinado(
    val respuesta: RespuestaHttp? = null,
    val borrador: BorradorDeConteo? = null,
    val sellosEnviados: Map<String, Pair<Double, String?>> = emptyMap(),
    val persistido: Boolean = true,
)

/**
 * Dueño de sesión de toda escritura remota de un conteo. El replay no depende de abrir Inventario;
 * el cierre nunca se reproduce solo y requiere una llamada explícita de la pantalla.
 *
 * hz:7dc9092c:D10 — también es el ÚNICO dueño de los reintentos: un avance o un descarte con respuesta pasajera
 * ([ConteoEnCurso.esPasajera]) se vuelve a mandar solo, con espera creciente por conteo, sin esperar otra tecla.
 */
@Singleton
class InventoryCountSyncCoordinator @Inject constructor(
    private val store: BorradorDeConteoStore,
    private val remote: InventoryCountTransport,
    private val connectivityMonitor: ConnectivityMonitor,
) {
    private val lifecycleLock = Any()
    private val drainLock = Mutex()
    private val locksPorConteo = ConcurrentHashMap<String, Mutex>()
    private val memoriaNoPersistida = ConcurrentHashMap<String, BorradorDeConteo>()

    /**
     * hz:7dc9092c:D9 — el último PUT de avance que el servidor rechazó por negocio (400/422), por conteo. La pasada de la
     * cola no vuelve a mandar EXACTAMENTE lo mismo: daría el mismo rechazo en cada flanco de red. Lo que pide la pantalla
     * sí sale (es la persona, y ahí se le enseña el motivo). El 403 y el 5xx siguen reintentando: eso sí puede volver.
     * ponytail: vive en memoria; tras reiniciar la app sale una vez más.
     */
    private val rechazadoPorNegocio = ConcurrentHashMap<String, Pair<Int, List<StockCountItem>>>()
    private val solicitudes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val _cambios = MutableSharedFlow<CambioDeSyncDeInventario>(extraBufferCapacity = 32)
    val cambios: SharedFlow<CambioDeSyncDeInventario> = _cambios.asSharedFlow()

    private var sessionJob: Job? = null
    private var generation = 0L

    /**
     * hz:7dc9092c:D10 — por llave (avance o descarte de UN conteo): cuántas respuestas pasajeras seguidas lleva y su
     * temporizador. Mientras el temporizador viva, ninguna pasada de la cola la manda; al vencer, una pasada manda sólo las
     * vencidas. Cualquier otra respuesta borra la llave: un 403/404 o un rechazo vuelven a salir sólo en un flanco de red,
     * como antes (D9). La tecla de la persona sale siempre. Todo vive en memoria: lo contado está en disco y la pasada de
     * arranque lo manda. ponytail: un temporizador por llave; con cientos de conteos a la vez, una sola cola ordenada por hora.
     */
    private val pasajerasSeguidas = ConcurrentHashMap<String, Int>()
    private val esperas = ConcurrentHashMap<String, Job>()
    private val vencidas = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var alcanceDeSesion: CoroutineScope? = null

    /** Reinicia la generación: login y cambio de sesión cancelan cualquier cola anterior. */
    fun start(scope: CoroutineScope): Unit = synchronized(lifecycleLock) {
        generation += 1
        val estaGeneracion = generation
        sessionJob?.cancel()
        olvidarEsperas()
        val disponible = combine(
            connectivityMonitor.isConnected,
            connectivityMonitor.isServerReachable,
        ) { red, servidor -> red && servidor }
        val nuevaSesion = scope.launch(start = CoroutineStart.LAZY) {
            launch {
                vencidas.collect {
                    // Codex código r2 #1: si vence sin servidor, espera a que vuelva (lee el estado, no el flanco: el flanco
                    // se pierde si llega mientras otra pasada sigue esperando una respuesta).
                    disponible.first { it }
                    drainAll(estaGeneracion, soloVencidas = true)
                }
            }
            launch {
                // Sin red del aparato las fallas eran de la red: al volver, todo sale en la pasada de reconexión, como hoy.
                connectivityMonitor.isConnected.collect { if (!it) olvidarEsperas() }
            }
            launch {
                disponible
                    .distinctUntilChanged()
                    .collect { disponible ->
                        if (disponible) drainAll(estaGeneracion)
                    }
            }
            launch {
                solicitudes.collect {
                    if (hayConexion()) drainAll(estaGeneracion)
                }
            }
        }
        // `viewModelScope` usa Main.immediate: si el job arranca en el lado derecho de la
        // asignación, el primer `combine(true, true)` puede llamar `drainAll` antes de que
        // `sessionJob` apunte a esta generación. `generacionVigente` la descarta y ya no hay otra
        // emisión hasta una reconexión. Publicar el job LAZY primero conserva ese arranque inicial.
        sessionJob = nuevaSesion
        alcanceDeSesion = CoroutineScope(scope.coroutineContext + nuevaSesion)
        nuevaSesion.start()
        Unit
    }

    fun stop() = synchronized(lifecycleLock) {
        generation += 1
        sessionJob?.cancel()
        sessionJob = null
        alcanceDeSesion = null
        olvidarEsperas()
    }

    fun solicitarSync() {
        solicitudes.tryEmit(Unit)
    }

    /** Cuenta trabajo que no puede perder su contexto al cerrar sesión. */
    fun blockingWorkCount(): Int = store.venuesConTrabajo().sumOf { venueId ->
        val b = store.leer(venueId)
        val borradorBloqueante = b != null && (
            b.pendientesDeEnviar.isNotEmpty() ||
                ConteoEnCurso.notaPendienteDeEnviar(b) ||
                b.conflictoRevision != null ||
                b.revisionConPutFinalConfirmado != null ||
                (b.countId == null && ConteoEnCurso.contadas(b.lineas) > 0)
            )
        (if (borradorBloqueante) 1 else 0) + store.cancelacionesPendientes(venueId).size
    }

    private suspend fun drainAll(expectedGeneration: Long, soloVencidas: Boolean = false) = drainLock.withLock {
        if (!generacionVigente(expectedGeneration)) return@withLock
        // El contrato permite cualquier List; se toma una foto porque un ACK puede mutar la
        // colección respaldante que entregue una implementación del store.
        val venuesEnMemoria = memoriaNoPersistida.values.map(BorradorDeConteo::venueId)
        for (venueId in (store.venuesConTrabajo().toList() + venuesEnMemoria).distinct().sorted()) {
            currentCoroutineContext().ensureActive()
            if (!generacionVigente(expectedGeneration)) return@withLock
            // Foto estable: reconocer una cancelación puede mutar la colección respaldante del
            // store mientras la recorremos (el contrato no exige una lista inmutable).
            val cancelaciones = store.cancelacionesPendientes(venueId).toList()
            val conteosEnMemoria = memoriaNoPersistida.values
                .filter { it.venueId == venueId }
                .mapNotNull(BorradorDeConteo::countId)
            val countIds = (listOfNotNull(store.leer(venueId)?.countId) + conteosEnMemoria).distinct()
            for (countId in countIds) {
                // La pasada del reloj sólo toca lo vencido: no toma el candado de un conteo ajeno (Codex código r3 #2). La
                // misma revisión se repite dentro del candado (r2 #2).
                if (cancelaciones.none { it.countId == countId } &&
                    (!soloVencidas || pasajerasSeguidas.containsKey(llaveDeAvance(venueId, countId)))
                ) {
                    sincronizarAvance(venueId, countId, expectedGeneration, soloVencida = soloVencidas)
                }
            }
            val soltadas = mutableListOf<String>()
            for (cancelacion in cancelaciones) {
                currentCoroutineContext().ensureActive()
                if (!generacionVigente(expectedGeneration)) return@withLock
                if (soloVencidas && !pasajerasSeguidas.containsKey(llaveDeDescarte(venueId, cancelacion.countId))) continue
                if (sincronizarCancelacion(cancelacion, expectedGeneration, soloVencida = soloVencidas)) soltadas += cancelacion.countId
            }
            // hz:7dc9092c:D17 — salió de la cola SIN cancelar (rechazada o soltada): ya no es barrera y el avance de
            // ese conteo sale en esta misma pasada (también en la del temporizador, D10). Una que sí canceló (2xx) no
            // cuenta: a ese conteo no se le manda nada.
            for (countId in countIds.filter { it in soltadas }) {
                sincronizarAvance(venueId, countId, expectedGeneration)
            }
        }
    }

    /** También lo usa el VM para conservar feedback inmediato; sigue pasando por el mismo lock. */
    suspend fun sincronizarAvanceAhora(
        venueId: String,
        countId: String,
        snapshotEnMemoria: BorradorDeConteo? = null,
    ): ResultadoDeAvanceCoordinado? {
        val g = synchronized(lifecycleLock) { generation.takeIf { sessionJob?.isActive == true } }
            ?: return null
        return sincronizarAvance(venueId, countId, g, snapshotEnMemoria, emitir = false)
    }

    /** Mantiene una revisión ya reconocida mientras el disco sigue rechazando el snapshot. */
    fun recordarSnapshotNoPersistido(borrador: BorradorDeConteo) {
        val countId = borrador.countId ?: return
        if (borrador.venueId.isBlank()) return
        val revision = borrador.revision
        memoriaNoPersistida.compute(clave(borrador.venueId, countId)) { _, anterior ->
            val candidato = if (anterior?.conflictoRevision != null && borrador.conflictoRevision == null) {
                borrador.copy(conflictoRevision = anterior.conflictoRevision)
            } else {
                borrador
            }
            when {
                anterior == null -> candidato
                (anterior.revision ?: -1) > (revision ?: -1) -> anterior
                anterior.revision == revision && anterior.actualizadoEn > candidato.actualizadoEn -> anterior
                else -> candidato
            }
        }
    }

    /** Copia volátil vigente para que un VM recreado no vuelva a la revisión atrasada del disco. */
    fun borradorNoPersistido(venueId: String): BorradorDeConteo? = memoriaNoPersistida.values
        .filter { it.venueId == venueId }
        .maxWithOrNull(compareBy<BorradorDeConteo>({ it.revision ?: -1 }, { it.actualizadoEn }))

    /** Quita la barrera volátil sólo cuando el disco ya cubre esa misma revisión y generación. */
    fun reconocerSnapshotPersistido(borrador: BorradorDeConteo) {
        val countId = borrador.countId ?: return
        memoriaNoPersistida.computeIfPresent(clave(borrador.venueId, countId)) { _, volatil ->
            if (esIgualOMasReciente(borrador, volatil)) null else volatil
        }
    }

    /**
     * La barrera de descarte toma el mismo lock que cualquier PUT. Captura la revisión DESPUÉS
     * del ACK en vuelo y borra+encola atómicamente; desde ese instante ningún drain manda líneas.
     *
     * [revisionConocida] es la revisión que la pantalla tiene del conteo abierto. Sólo se usa si no hay borrador:
     * hz:fadcb147:D26 — sin nada contado no hay borrador en disco, la cancelación nacía sin revisión y la cola la
     * soltaba sin mandarla; el conteo seguía «En progreso» en el SERVIDOR.
     */
    suspend fun descartarManualmente(venueId: String, countId: String?, revisionConocida: Int? = null): Boolean {
        val key = countId ?: "ciclo-local"
        val guardado = lockPara(venueId, key).withLock {
            val disco = store.leer(venueId)
            if (disco != null && disco.countId != countId) return@withLock false
            val actual = countId?.let { seleccionarBorrador(venueId, it, null)?.borrador } ?: disco
            // El PUT que tenía el lock puede haber terminado en 409 mientras esta intención de
            // descarte esperaba. Se relee aquí, dentro del mismo lock, incluyendo el snapshot RAM
            // cuando el marcador de conflicto no pudo persistirse.
            if (actual?.conflictoRevision != null) return@withLock false
            // hz:7dc9092c:D17 — una cancelación vieja de este conteo que nunca puede salir haría que la nueva no
            // entrara (sólo cabe una por conteo) y luego se soltaría: el descarte se perdería. Se quita primero.
            val previa = store.cancelacionesPendientes(venueId).firstOrNull { it.countId == countId.orEmpty() }
            if (previa != null && noPuedeSalir(previa) &&
                !store.quitarCancelacionPendiente(venueId, previa.countId)
            ) {
                return@withLock false
            }
            val expectedRevision = if (actual != null) actual.revision else revisionConocida
            // hz:fadcb147:D35 — si el último guardado desde esta misma revisión perdió su respuesta, el descarte sale con su
            // número (orden siguiente) y el SERVIDOR lo acepta encima. Desde otra revisión, sin número, como siempre.
            val envio = countId?.let { store.envioVigente(venueId, it) }
                ?.takeIf { it.base == expectedRevision }
                ?.let { it.copy(seq = it.seq + 1) }
            store.descartarYEncolarCancelacion(
                venueId = venueId,
                countId = countId.orEmpty(),
                expectedRevision = expectedRevision,
                envio = envio,
            )
        }
        if (guardado) {
            if (countId != null) {
                memoriaNoPersistida.remove(clave(venueId, countId))
                // Un descarte nuevo sale en la siguiente pasada aunque el anterior de este conteo estuviera en espera.
                olvidarLlave(llaveDeDescarte(venueId, countId))
            }
            solicitarSync()
        }
        return guardado
    }

    /**
     * hz:7dc9092c:D12 — la única salida de una copia que ya no se puede seguir (409 de revisión o
     * base desconocida): se borra SÓLO de este aparato. Sin cancelación, sin cola y sin red; el
     * conteo del servidor no cambia. Mismo lock que los PUT: si el que tenía el lock terminó en 200,
     * la copia ya no está en conflicto y no se toca (para eso está el descarte normal). Con [cerradoEnServidor]
     * (otro aparato lo completó o canceló: un estado final), tampoco hay nada que cancelar allá (Codex D12 r2 #2).
     */
    suspend fun descartarCopiaEnConflicto(venueId: String, countId: String, cerradoEnServidor: Boolean = false): Boolean =
        lockPara(venueId, countId).withLock {
            val actual = seleccionarBorrador(venueId, countId, null)?.borrador ?: return@withLock false
            if (!cerradoEnServidor && actual.conflictoRevision == null && actual.revision != null) return@withLock false
            if (store.leer(venueId)?.countId == countId && !store.borrar(venueId)) return@withLock false
            memoriaNoPersistida.remove(clave(venueId, countId))
            true
        }

    private suspend fun sincronizarAvance(
        venueId: String,
        countId: String,
        expectedGeneration: Long,
        snapshotEnMemoria: BorradorDeConteo? = null,
        emitir: Boolean = true,
        soloVencida: Boolean = false,
    ): ResultadoDeAvanceCoordinado? = lockPara(venueId, countId).withLock {
        if (!generacionVigente(expectedGeneration) || !hayConexion()) return@withLock null
        if (store.cancelacionesPendientes(venueId).any { it.countId == countId }) return@withLock null
        val llave = llaveDeAvance(venueId, countId)
        // D10: dentro del candado, para que una pasada que esperaba turno no se salte una espera recién armada.
        if (emitir && !puedeSalirDeLaCola(llave, soloVencida)) return@withLock null
        val seleccionado = seleccionarBorrador(venueId, countId, snapshotEnMemoria) ?: return@withLock null
        val draft = seleccionado.borrador
        if (draft.conflictoRevision != null) return@withLock null
        val items = ConteoEnCurso.lineasParaEnviar(draft.lineas, draft.pendientesDeEnviar)
        if (items.isEmpty()) return@withLock null
        val revision = draft.revision
        if (revision == null) {
            val marcado = draft.copy(
                conflictoRevision = ConflictoRevision(
                    code = ConteoEnCurso.CODIGO_REVISION_DESCONOCIDA,
                    message = ConteoEnCurso.REVISION_DESCONOCIDA,
                    venueId = venueId,
                    countId = countId,
                ),
            )
            val persistido = store.guardarConflicto(venueId, countId, marcado.conflictoRevision!!)
            if (!persistido || seleccionado.desdeMemoria) {
                memoriaNoPersistida[clave(venueId, countId)] = marcado
            }
            if (emitir) emitirCambio(venueId, countId, null)
            return@withLock ResultadoDeAvanceCoordinado(borrador = marcado, persistido = persistido)
        }
        val peticion = revision to items
        if (emitir && rechazadoPorNegocio[clave(venueId, countId)] == peticion) return@withLock null
        val sellos = items.associate { it.id to (it.counted to it.countedAt) }
        // hz:fadcb147:D35 — sólo lleva número lo que salió del DISCO: así lo guardado con ese número nunca es más viejo que lo
        // que viajó con él. Una foto de memoria (el disco falló) sale sin número, como antes.
        val envio = if (draft == seleccionado.durableAlSeleccionar) store.prepararEnvio(venueId, countId, revision) else null
        val respuesta = if (envio != null) {
            remote.enviarAvance(venueId, countId, items, revision, envio)
        } else {
            remote.enviarAvance(venueId, countId, items, revision)
        }
        when (respuesta.code) {
            400, 422 -> rechazadoPorNegocio[clave(venueId, countId)] = peticion
            in 200..299 -> rechazadoPorNegocio.remove(clave(venueId, countId))
        }
        if (!generacionVigente(expectedGeneration)) {
            return@withLock ResultadoDeAvanceCoordinado(respuesta = respuesta, borrador = draft, sellosEnviados = sellos, persistido = false)
        }
        anotarDesenlace(llave, respuesta)
        val resultado = procesarRespuestaDeAvance(
            venueId = venueId,
            countId = countId,
            expectedRevision = revision,
            respuesta = respuesta,
            snapshot = draft,
            sellos = sellos,
            desdeMemoria = seleccionado.desdeMemoria,
            durableAlSeleccionar = seleccionado.durableAlSeleccionar,
            conEnvio = envio != null,
        )
        if (emitir) emitirCambio(venueId, countId, respuesta)
        resultado
    }

    /** Devuelve `true` si la cancelación salió de la cola SIN cancelar el conteo (hz:7dc9092c:D17). */
    private suspend fun sincronizarCancelacion(
        cancelacion: CancelacionPendienteDeConteo,
        expectedGeneration: Long,
        soloVencida: Boolean = false,
    ): Boolean = lockPara(cancelacion.venueId, cancelacion.countId).withLock {
        if (!generacionVigente(expectedGeneration)) return@withLock false
        val vigente = store.cancelacionesPendientes(cancelacion.venueId)
            .firstOrNull { it.countId == cancelacion.countId } ?: return@withLock false
        // hz:7dc9092c:D17 — nunca puede salir: se suelta sin tocar la red. Si el disco no deja, la próxima pasada.
        if (noPuedeSalir(vigente)) return@withLock store.quitarCancelacionPendiente(vigente.venueId, vigente.countId)
        if (!hayConexion()) return@withLock false
        val llave = llaveDeDescarte(vigente.venueId, vigente.countId)
        if (!puedeSalirDeLaCola(llave, soloVencida)) return@withLock false
        val expectedRevision = vigente.expectedRevision ?: return@withLock false
        // hz:fadcb147:D35 — el descarte que sale detrás de un guardado cuya respuesta se perdió lleva su número.
        val writeId = vigente.writeId
        val writeSeq = vigente.writeSeq
        val envio = if (writeId != null && writeSeq != null) EnvioDeConteo(vigente.countId, writeId, expectedRevision, writeSeq) else null
        val conEnvio = envio != null
        val respuesta = if (envio != null) {
            remote.cancelStockCount(vigente.venueId, vigente.countId, expectedRevision, envio)
        } else {
            remote.cancelStockCount(vigente.venueId, vigente.countId, expectedRevision)
        }
        if (!generacionVigente(expectedGeneration)) return@withLock false
        val soltada = when {
            respuesta.code in 200..299 && esAcuse(expectedRevision, respuesta.revision, conEnvio) -> {
                store.quitarCancelacionPendiente(vigente.venueId, vigente.countId)
                false
            }
            // hz:7dc9092c:D17 — el SERVIDOR ya decidió y reenviarla no lo cambia nunca: la revisión sólo sube,
            // y un 409 sin código con la revisión al día sólo sale de un conteo ya CANCELLED o COMPLETED
            // (`cancelStockCount`; APPLYING trae su código). Gana lo del servidor: sale de la cola sin cancelar nada.
            // Se decide por el código, nunca por el texto. Si la app muere antes de quitarla, se vuelve a mandar
            // igual y el SERVIDOR contesta lo mismo.
            respuesta.codigo == ConteoEnCurso.CODIGO_CONFLICTO_REVISION || esRechazoSinCodigo(respuesta) ->
                store.quitarCancelacionPendiente(vigente.venueId, vigente.countId)
            // APPLYING, 403, 5xx, sin red y un 409 que no viene del SERVIDOR permanecen en cola.
            else -> false
        }
        anotarDesenlace(llave, respuesta)
        _cambios.tryEmit(CambioDeSyncDeInventario(vigente.venueId, vigente.countId, null, respuesta))
        soltada
    }

    /** PUT final + confirm, únicamente después de una acción explícita del usuario. */
    suspend fun cerrarManualmente(venueId: String, countId: String): ResultadoDeCierreCoordinado {
        val g = synchronized(lifecycleLock) { generation.takeIf { sessionJob?.isActive == true } }
            ?: return ResultadoDeCierreCoordinado()
        return lockPara(venueId, countId).withLock {
            if (!generacionVigente(g) || !hayConexion()) {
                return@withLock ResultadoDeCierreCoordinado()
            }
            if (store.cancelacionesPendientes(venueId).any { it.countId == countId }) {
                return@withLock ResultadoDeCierreCoordinado()
            }
            var draft = store.leer(venueId)?.takeIf { it.countId == countId }
                ?: return@withLock ResultadoDeCierreCoordinado()
            if (draft.conflictoRevision != null) return@withLock ResultadoDeCierreCoordinado()

            var put: RespuestaHttp? = null
            if (!ConteoEnCurso.puedeReintentarConfirmacion(draft)) {
                val revision = draft.revision
                if (revision == null) {
                    guardarRevisionDesconocida(venueId, countId)
                    return@withLock ResultadoDeCierreCoordinado()
                }
                val items = draft.lineas.filter { it.yaSeConto }
                val nota = draft.nota.takeIf { ConteoEnCurso.notaPendienteDeEnviar(draft) }
                val sellos = items.associate { it.id to (it.counted to it.countedAt) }
                // hz:fadcb147:D35 — el final sale del disco: lleva número, y si su respuesta se pierde el siguiente toque de
                // «Terminar» vuelve a mandarlo con el mismo número y confirma con la revisión que regresó.
                val envio = store.prepararEnvio(venueId, countId, revision)
                put = if (envio != null) {
                    remote.enviarFinal(venueId, countId, items, nota, revision, envio)
                } else {
                    remote.enviarFinal(venueId, countId, items, nota, revision)
                }
                if (!generacionVigente(g)) return@withLock ResultadoDeCierreCoordinado(put = put)
                procesarRespuestaPut(
                    venueId = venueId,
                    countId = countId,
                    expectedRevision = revision,
                    respuesta = put,
                    sellos = sellos,
                    notaEnviada = nota,
                    esFinal = true,
                    conEnvio = envio != null,
                )
                draft = store.leer(venueId)?.takeIf { it.countId == countId }
                    ?: return@withLock ResultadoDeCierreCoordinado(put = put)
                if (!ConteoEnCurso.puedeReintentarConfirmacion(draft)) {
                    return@withLock ResultadoDeCierreCoordinado(put = put)
                }
            }

            val baseDeConfirmacion = draft.revisionConPutFinalConfirmado!!
            val confirm = remote.confirmarConteo(venueId, countId, baseDeConfirmacion)
            if (!generacionVigente(g)) return@withLock ResultadoDeCierreCoordinado(put, confirm)
            val conflicto = confirm.conflictoRevision
            val confirmReconocido = confirm.code in 200..299 &&
                esRevisionSiguiente(baseDeConfirmacion, confirm.revision)
            when {
                confirmReconocido -> Unit
                confirm.code in 200..299 -> guardarRevisionDesconocida(venueId, countId)
                confirm.codigo == ConteoEnCurso.CODIGO_CONFLICTO_REVISION && conflicto != null -> {
                    store.guardarConflicto(venueId, countId, conflicto)
                    emitirCambio(venueId, countId, confirm)
                }
                // STOCK_COUNT_APPLYING es transitorio: conserva stage y no crea conflicto.
                else -> emitirCambio(venueId, countId, confirm)
            }
            ResultadoDeCierreCoordinado(
                put = put,
                confirm = confirm,
                completado = confirmReconocido,
            )
        }
    }

    private fun procesarRespuestaPut(
        venueId: String,
        countId: String,
        expectedRevision: Int,
        respuesta: RespuestaHttp,
        sellos: Map<String, Pair<Double, String?>>,
        notaEnviada: String?,
        esFinal: Boolean,
        conEnvio: Boolean,
    ) {
        when {
            respuesta.code in 200..299 -> {
                val nuevaRevision = respuesta.revision
                if (!esAcuse(expectedRevision, nuevaRevision, conEnvio)) {
                    guardarRevisionDesconocida(venueId, countId)
                } else {
                    val revisionReconocida = requireNotNull(nuevaRevision)
                    store.reconocerPut(
                        venueId = venueId,
                        countId = countId,
                        expectedRevision = expectedRevision,
                        nuevaRevision = revisionReconocida,
                        sellos = sellos,
                        notaEnviada = notaEnviada,
                        esFinal = esFinal,
                    )
                    emitirCambio(venueId, countId, respuesta)
                }
            }
            respuesta.codigo == ConteoEnCurso.CODIGO_CONFLICTO_REVISION -> {
                respuesta.conflictoRevision?.let { store.guardarConflicto(venueId, countId, it) }
                emitirCambio(venueId, countId, respuesta)
            }
            // Incluye STOCK_COUNT_APPLYING, 403, fallos de transporte y 5xx: nunca se reconoce.
            else -> emitirCambio(venueId, countId, respuesta)
        }
    }

    private fun procesarRespuestaDeAvance(
        venueId: String,
        countId: String,
        expectedRevision: Int,
        respuesta: RespuestaHttp,
        snapshot: BorradorDeConteo,
        sellos: Map<String, Pair<Double, String?>>,
        desdeMemoria: Boolean,
        durableAlSeleccionar: BorradorDeConteo?,
        conEnvio: Boolean,
    ): ResultadoDeAvanceCoordinado {
        val key = clave(venueId, countId)
        when {
            respuesta.code in 200..299 -> {
                val nuevaRevision = respuesta.revision
                if (!esAcuse(expectedRevision, nuevaRevision, conEnvio)) {
                    val conflicto = ConflictoRevision(
                        code = ConteoEnCurso.CODIGO_REVISION_DESCONOCIDA,
                        message = ConteoEnCurso.REVISION_DESCONOCIDA,
                        venueId = venueId,
                        countId = countId,
                    )
                    val estado = guardarConflictoDeAvance(
                        key,
                        venueId,
                        countId,
                        expectedRevision,
                        snapshot,
                        conflicto,
                        desdeMemoria,
                        durableAlSeleccionar,
                    )
                    return ResultadoDeAvanceCoordinado(respuesta, estado.borrador, sellos, estado.persistido)
                }
                val revisionReconocida = requireNotNull(nuevaRevision)

                val ackPersistido = if (desdeMemoria) {
                    store.reconocerPutDesdeMemoria(
                        venueId,
                        countId,
                        expectedRevision,
                        revisionReconocida,
                        snapshot,
                        durableAlSeleccionar,
                        sellos,
                    )
                } else {
                    store.reconocerPut(
                        venueId = venueId,
                        countId = countId,
                        expectedRevision = expectedRevision,
                        nuevaRevision = revisionReconocida,
                        sellos = sellos,
                        notaEnviada = null,
                        esFinal = false,
                    )
                }
                val estado = fusionarAckEnMemoria(
                    key = key,
                    snapshotEnviado = snapshot,
                    expectedRevision = expectedRevision,
                    nuevaRevision = revisionReconocida,
                    sellos = sellos,
                    durable = store.leer(venueId)?.takeIf { it.countId == countId },
                    durableAlSeleccionar = durableAlSeleccionar,
                    ackPersistido = ackPersistido,
                )
                return ResultadoDeAvanceCoordinado(respuesta, estado.borrador, sellos, estado.persistido)
            }

            respuesta.codigo == ConteoEnCurso.CODIGO_CONFLICTO_REVISION -> {
                val conflicto = respuesta.conflictoRevision ?: ConflictoRevision(
                    code = ConteoEnCurso.CODIGO_CONFLICTO_REVISION,
                    message = ConteoEnCurso.CONFLICTO_REVISION,
                    venueId = venueId,
                    countId = countId,
                    expectedRevision = expectedRevision,
                )
                val estado = guardarConflictoDeAvance(
                    key,
                    venueId,
                    countId,
                    expectedRevision,
                    snapshot,
                    conflicto,
                    desdeMemoria,
                    durableAlSeleccionar,
                )
                return ResultadoDeAvanceCoordinado(respuesta, estado.borrador, sellos, estado.persistido)
            }

            else -> {
                // APPLYING, 403, transporte y 5xx conservan exactamente la foto RAM para el
                // siguiente intento. Ninguno reconoce líneas ni inventa una revisión.
                val estado = conservarFotoMasReciente(
                    key,
                    snapshot,
                    desdeMemoria,
                    durableAlSeleccionar,
                    store.leer(venueId)?.takeIf { it.countId == countId },
                )
                return ResultadoDeAvanceCoordinado(respuesta, estado.borrador, sellos, estado.persistido)
            }
        }
    }

    private data class EstadoVolatil(
        val borrador: BorradorDeConteo,
        val persistido: Boolean,
    )

    /**
     * El PUT viaja sin impedir que la UI siga contando. El ACK actualiza atómicamente la foto que
     * exista AL VOLVER: avanza su revisión, pero sólo quita sellos que todavía sean idénticos.
     */
    private fun fusionarAckEnMemoria(
        key: String,
        snapshotEnviado: BorradorDeConteo,
        expectedRevision: Int,
        nuevaRevision: Int,
        sellos: Map<String, Pair<Double, String?>>,
        durable: BorradorDeConteo?,
        durableAlSeleccionar: BorradorDeConteo?,
        ackPersistido: Boolean,
    ): EstadoVolatil {
        var efectivo = durable ?: aplicarAckASnapshot(snapshotEnviado, expectedRevision, nuevaRevision, sellos)
        var requiereMemoria = !ackPersistido
        memoriaNoPersistida.compute(key) { _, actual ->
            val concurrente = actual != null && actual != snapshotEnviado &&
                (actual.conflictoRevision != null || esIgualOMasReciente(actual, snapshotEnviado))
            val durablePosterior = durable != durableAlSeleccionar
            val base = when {
                concurrente -> requireNotNull(actual)
                ackPersistido && durable != null -> durable
                durable != null && (durable.revision ?: -1) > expectedRevision -> durable
                durablePosterior && durable != null -> durable
                else -> snapshotEnviado
            }
            efectivo = aplicarAckASnapshot(base, expectedRevision, nuevaRevision, sellos)
            requiereMemoria = !ackPersistido || concurrente
            efectivo.takeIf { requiereMemoria }
        }
        return EstadoVolatil(efectivo, persistido = !requiereMemoria)
    }

    private fun aplicarAckASnapshot(
        borrador: BorradorDeConteo,
        expectedRevision: Int,
        nuevaRevision: Int,
        sellos: Map<String, Pair<Double, String?>>,
    ): BorradorDeConteo {
        if ((borrador.revision ?: -1) > expectedRevision) return borrador
        if (borrador.revision != expectedRevision) return borrador
        val vigentes = borrador.lineas.associate { it.id to (it.counted to it.countedAt) }
        val confirmadas = sellos.filter { (id, sello) -> vigentes[id] == sello }.keys
        return borrador.copy(
            revision = nuevaRevision,
            pendientesDeEnviar = borrador.pendientesDeEnviar - confirmadas,
            // Si apareció un conflicto mientras viajaba, un ACK anterior no lo borra.
            conflictoRevision = borrador.conflictoRevision,
            revisionConPutFinalConfirmado = null,
        )
    }

    private fun guardarConflictoDeAvance(
        key: String,
        venueId: String,
        countId: String,
        expectedRevision: Int,
        snapshot: BorradorDeConteo,
        conflicto: ConflictoRevision,
        desdeMemoria: Boolean,
        durableAlSeleccionar: BorradorDeConteo?,
    ): EstadoVolatil {
        val durableAhora = store.leer(venueId)?.takeIf { it.countId == countId }
        var habiaMemoria = false
        var marcado = snapshot.copy(conflictoRevision = conflicto)
        memoriaNoPersistida.compute(key) { _, actual ->
            habiaMemoria = actual != null
            val concurrente = actual != null && actual != snapshot &&
                (actual.conflictoRevision != null || esIgualOMasReciente(actual, snapshot))
            val base = when {
                concurrente -> requireNotNull(actual)
                durableAhora != durableAlSeleccionar && durableAhora != null -> durableAhora
                else -> snapshot
            }
            marcado = base.copy(conflictoRevision = conflicto)
            marcado
        }
        val guardado = if (marcado.revision != expectedRevision) {
            false
        } else if (desdeMemoria || habiaMemoria) {
            store.guardarSnapshotReconocido(
                venueId,
                countId,
                expectedRevision,
                marcado,
                durableAlSeleccionar,
            )
        } else {
            store.guardarConflicto(venueId, countId, conflicto)
        }
        if (guardado) memoriaNoPersistida.remove(key, marcado)
        val pendiente = memoriaNoPersistida[key]
        val efectivo = pendiente ?: store.leer(venueId)?.takeIf { it.countId == countId } ?: marcado
        return EstadoVolatil(efectivo, persistido = guardado && pendiente == null)
    }

    private fun conservarFotoMasReciente(
        key: String,
        snapshot: BorradorDeConteo,
        desdeMemoria: Boolean,
        durableAlSeleccionar: BorradorDeConteo?,
        durableAhora: BorradorDeConteo?,
    ): EstadoVolatil {
        var efectivo = snapshot
        var requiereMemoria = desdeMemoria
        memoriaNoPersistida.compute(key) { _, actual ->
            val concurrente = actual != null && actual != snapshot &&
                (actual.conflictoRevision != null || esIgualOMasReciente(actual, snapshot))
            efectivo = when {
                concurrente -> requireNotNull(actual)
                durableAhora != durableAlSeleccionar && durableAhora != null -> durableAhora
                else -> snapshot
            }
            requiereMemoria = desdeMemoria || actual != null
            efectivo.takeIf { requiereMemoria }
        }
        return EstadoVolatil(efectivo, persistido = !requiereMemoria)
    }

    private data class BorradorSeleccionado(
        val borrador: BorradorDeConteo,
        val desdeMemoria: Boolean,
        val durableAlSeleccionar: BorradorDeConteo?,
    )

    private fun seleccionarBorrador(
        venueId: String,
        countId: String,
        propuesto: BorradorDeConteo?,
    ): BorradorSeleccionado? {
        val disco = store.leer(venueId)?.takeIf { it.countId == countId }
        var memoria = memoriaNoPersistida[clave(venueId, countId)]?.takeIf { it.countId == countId }
        val ram = propuesto?.takeIf { it.venueId == venueId && it.countId == countId }

        // Cuando el VM consiguió reintentar la persistencia, la copia volátil deja de ser una
        // barrera. Se poda aquí también para cubrir persistencias hechas fuera del coordinador.
        if (disco != null && memoria != null && disco == memoria) {
            memoriaNoPersistida.remove(clave(venueId, countId), memoria)
            memoria = null
        }

        // Un conflicto durable siempre bloquea; una foto RAM sin conflicto no puede borrarlo.
        disco?.takeIf { it.conflictoRevision != null }?.let { return BorradorSeleccionado(it, false, disco) }
        memoria?.takeIf { it.conflictoRevision != null }?.let { return BorradorSeleccionado(it, true, disco) }
        ram?.takeIf { it.conflictoRevision != null }?.let { return BorradorSeleccionado(it, true, disco) }

        var elegido: BorradorSeleccionado? = disco?.let { BorradorSeleccionado(it, false, disco) }
        listOfNotNull(
            memoria?.let { BorradorSeleccionado(it, true, disco) },
            ram?.let { BorradorSeleccionado(it, true, disco) },
        ).forEach { candidato ->
            val actual = elegido
            if (actual == null || esIgualOMasReciente(candidato.borrador, actual.borrador)) {
                elegido = candidato
            }
        }
        return elegido
    }

    private fun esIgualOMasReciente(candidato: BorradorDeConteo, actual: BorradorDeConteo): Boolean {
        val revisionCandidata = candidato.revision ?: -1
        val revisionActual = actual.revision ?: -1
        return revisionCandidata > revisionActual ||
            (revisionCandidata == revisionActual && candidato.actualizadoEn >= actual.actualizadoEn)
    }

    private fun esRevisionSiguiente(base: Int, recibida: Int?): Boolean =
        base < Int.MAX_VALUE && recibida == base + 1

    /**
     * hz:fadcb147:D35 — con número, el SERVIDOR pudo aceptar este envío encima de otros del MISMO número cuya respuesta se
     * perdió: cualquier revisión mayor que la base es su acuse. Sin número, sólo la siguiente.
     */
    private fun esAcuse(base: Int, recibida: Int?, conEnvio: Boolean): Boolean =
        if (conEnvio) recibida != null && recibida > base else esRevisionSiguiente(base, recibida)

    private fun guardarRevisionDesconocida(venueId: String, countId: String) {
        store.guardarConflicto(
            venueId,
            countId,
            ConflictoRevision(
                code = ConteoEnCurso.CODIGO_REVISION_DESCONOCIDA,
                message = ConteoEnCurso.REVISION_DESCONOCIDA,
                venueId = venueId,
                countId = countId,
            ),
        )
        emitirCambio(venueId, countId, null)
    }

    /** hz:7dc9092c:D17 — sin revisión, o marcada «para revisión» por una versión anterior: nunca se mandaría. */
    private fun noPuedeSalir(c: CancelacionPendienteDeConteo) = c.conflictoRevision != null || c.expectedRevision == null

    /** Un 409 del SERVIDOR (cuerpo con `message`) sin `code`. Uno sin cuerpo del servidor (un proxy) no cuenta. */
    private fun esRechazoSinCodigo(r: RespuestaHttp) = r.code == 409 && r.codigo == null && r.mensaje != null

    private fun emitirCambio(venueId: String, countId: String, respuesta: RespuestaHttp?) {
        val borrador = memoriaNoPersistida[clave(venueId, countId)]
            ?: store.leer(venueId)?.takeIf { it.countId == countId }
        _cambios.tryEmit(CambioDeSyncDeInventario(venueId, countId, borrador, respuesta))
    }

    private fun llaveDeAvance(venueId: String, countId: String) = "avance\u0000" + clave(venueId, countId)
    private fun llaveDeDescarte(venueId: String, countId: String) = "descarte\u0000" + clave(venueId, countId)

    /**
     * D10: sin espera viva y, en la pasada del reloj, todavía vencida (Codex código r2 #2: la tecla pudo recibir un 403 mientras
     * la pasada esperaba el candado). Sólo lo consultan las pasadas de la cola; la tecla de la persona sale siempre.
     */
    private fun puedeSalirDeLaCola(llave: String, soloVencida: Boolean) =
        esperas[llave]?.isActive != true && (!soloVencida || pasajerasSeguidas.containsKey(llave))

    /**
     * D10: una pasajera suma un intento y arranca SU temporizador; cualquier otra respuesta la olvida. Una respuesta que llega
     * después de un corte de red también arma (desde 5 s): nunca se queda sin quién la vuelva a mandar (Codex código r1 #1).
     */
    private fun anotarDesenlace(llave: String, respuesta: RespuestaHttp) =
        synchronized(lifecycleLock) {
            if (!ConteoEnCurso.esPasajera(respuesta)) {
                olvidarLlave(llave)
                return@synchronized
            }
            val intentos = pasajerasSeguidas.merge(llave, 1, Int::plus) ?: 1
            val alcance = alcanceDeSesion ?: return@synchronized
            val temporizador = alcance.launch(start = CoroutineStart.LAZY) {
                delay(esperaAntesDeReintentar(intentos, PRIMERA_ESPERA_DEL_CONTEO, TOPE_DE_ESPERA_DEL_CONTEO))
                esperas.remove(llave, coroutineContext.job)
                vencidas.tryEmit(Unit)
            }
            esperas.put(llave, temporizador)?.cancel()
            temporizador.start()
        }

    private fun olvidarLlave(llave: String) = synchronized(lifecycleLock) {
        pasajerasSeguidas.remove(llave)
        esperas.remove(llave)?.cancel()
    }

    private fun olvidarEsperas() = synchronized(lifecycleLock) {
        esperas.values.forEach(Job::cancel)
        esperas.clear()
        pasajerasSeguidas.clear()
    }

    private fun lockPara(venueId: String, countId: String): Mutex =
        locksPorConteo.computeIfAbsent(clave(venueId, countId)) { Mutex() }

    private fun clave(venueId: String, countId: String): String = "$venueId\u0000$countId"

    private fun generacionVigente(expected: Long): Boolean = synchronized(lifecycleLock) {
        expected == generation && sessionJob?.isActive == true
    }

    private fun hayConexion(): Boolean =
        connectivityMonitor.isConnected.value && connectivityMonitor.isServerReachable.value
}
