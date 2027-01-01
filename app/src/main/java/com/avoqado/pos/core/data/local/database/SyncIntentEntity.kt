package com.avoqado.pos.core.data.local.database

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

internal const val INTENTS_SIN_RESOLVER_SQL = "SELECT type, status, payload_json, created_at FROM pos_sync_intents WHERE venue_id = :venueId AND status IN ('PENDING','HELD','REJECTED') ORDER BY seq"

data class IntentSinResolver(
    @ColumnInfo(name = "type") val type: String,
    @ColumnInfo(name = "status") val status: String,
    @ColumnInfo(name = "payload_json") val payloadJson: String,
    @ColumnInfo(name = "created_at") val createdAt: Long = 0,
)

/** hz:74e85c6b:D2: lo que este aparato canceló o separó, en la cola o ya confirmado: decide si una comanda atrasada todavía se manda. */
internal const val CANCELADAS_Y_SEPARADAS_SQL = "SELECT type, status, payload_json, created_at FROM pos_sync_intents WHERE venue_id = :venueId AND status != 'REJECTED' AND type IN ('CANCEL_ORDER','SPLIT_ORDER','SPLIT_BY_SEAT')"

/** D5 · B2a: las mismas filas, con su id (la llave de la ronda o del cobro). */
internal const val FILAS_SIN_RESOLVER_SQL = "SELECT id, type, status, payload_json, q15Reason, seq FROM pos_sync_intents WHERE venue_id = :venueId AND status IN ('PENDING','HELD','REJECTED')"

data class FilaSinResolver(
    @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "type") val type: String,
    @ColumnInfo(name = "status") val status: String,
    @ColumnInfo(name = "payload_json") val payloadJson: String,
    val q15Reason: String? = null,
    val seq: Long = 0,
)

/** D5 · B2b: lo que la foto de una mesa necesita de la cola: lo posterior a ella (cualquier estado) y lo que sigue sin resolver. */
/** D5 · B3 (C3): el rechazo de «Liberar mesa» porque la cuenta debe (código genérico `BUSINESS_RULE`, texto del SERVIDOR). */
internal const val RECHAZO_MESA_CON_SALDO = "Cannot clear table with unpaid order"
/** D7: la ronda que llegó a una cuenta que otra caja ya cobró (texto fijo del SERVIDOR: las apps lo comparan, no se traduce allá). */
internal const val RECHAZO_RONDA_CUENTA_COBRADA = "Cannot add items to a paid order"
/**
 * El mismo «Liberar mesa» rechazado varias veces porque la cuenta debe (misma mesa) cuenta una vez, como se ve en la lista. Un rechazo
 * con otro motivo cuenta aparte (Codex b2b-r4).
 */
internal const val REJECTED_COUNT_SQL = "SELECT COUNT(*) FROM (SELECT 1 FROM pos_sync_intents WHERE venue_id = :venueId AND status = 'REJECTED' AND q15Reason IS NULL GROUP BY CASE WHEN type = 'CLEAR_TABLE' AND error_code = 'BUSINESS_RULE' AND message LIKE '$RECHAZO_MESA_CON_SALDO%' THEN 'CLEAR_TABLE|' || payload_json ELSE id END)"

/** El «Liberar mesa» rechazado porque la cuenta debe: sus gemelos (misma mesa, mismo motivo) se ven y se resuelven juntos. */
internal fun SyncIntentEntity.esMesaConSaldo() =
    type == "CLEAR_TABLE" && errorCode == "BUSINESS_RULE" && message?.startsWith(RECHAZO_MESA_CON_SALDO) == true
/**
 * Cuenta con nombre (Codex r7, r8 #3): sólo las aperturas de ficha (`OPEN_TABLE` con `customerName`) ya confirmadas DESPUÉS de la secuencia
 * [desdeSeq], en orden de la cola y por páginas de [tope]: quien lee pagina hasta agotarlas (`paginarPorSecuencia`), así ninguna se esconde.
 */
internal const val APERTURAS_CON_NOMBRE_CONFIRMADAS_SQL = "SELECT id, seq, payload_json, created_at FROM pos_sync_intents WHERE venue_id = :venueId AND status = 'ACKED' AND type = 'OPEN_TABLE' AND payload_json LIKE '%\"customerName\"%' AND seq > :desdeSeq ORDER BY seq ASC LIMIT :tope"

data class AperturaConfirmadaFila(
    @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "seq") val seq: Long,
    @ColumnInfo(name = "payload_json") val payloadJson: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
)

internal const val FILAS_DESDE_SQL = "SELECT id, type, status, seq, payload_json FROM pos_sync_intents WHERE venue_id = :venueId AND (seq > :desde OR status IN ('PENDING','HELD','REJECTED'))"

/** hz:0dc01bdd:D1, hz:15ec4b14:D25 y hz:2eb4740a:D14: los cambios de «tipo de pedido», de nota y de cliente (su grupo) hechos en este aparato, también los ya confirmados (se limpian a los 7 días). */
internal const val CAMBIOS_DE_TIPO_SQL = "SELECT id, type, status, seq, payload_json FROM pos_sync_intents WHERE venue_id = :venueId AND type = 'UPDATE_DETAILS' AND status != 'REJECTED' AND (payload_json LIKE '%\"orderType\"%' OR payload_json LIKE '%\"notes\"%' OR payload_json LIKE '%\"customerGroupId\"%') ORDER BY seq"

data class FilaConSecuencia(
    @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "type") val type: String,
    @ColumnInfo(name = "status") val status: String,
    @ColumnInfo(name = "seq") val seq: Long,
    @ColumnInfo(name = "payload_json") val payloadJson: String,
)

/**
 * Offline-first Corte B — el OUTBOX de intents (patrón "Libreta" de la TPV
 * generalizado a mutaciones de orden). Toda acción de mesas hecha sin red se
 * escribe aquí ANTES de cualquier efecto y se reproduce al reconectar contra
 * POST /mobile/venues/:id/sync/intents (FIFO por dispositivo, viejo→nuevo).
 *
 * `id` = UUID generado en el dispositivo = idempotencyKey del server: un
 * reintento devuelve el MISMO ack sin re-aplicar (cero duplicados por
 * construcción). Los REJECTED se conservan visibles (cuarentena) — NUNCA se
 * borra un intent en silencio.
 */
@Entity(tableName = "pos_sync_intents", indices = [Index(value = ["venue_id", "q15Reason", "q15ReviewedAt", "q15DetectedAt", "id"]), Index(value = ["venue_id", "capturedOrderRef"])])
data class SyncIntentEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,
    @ColumnInfo(name = "venue_id")
    val venueId: String,
    /** Empleado que originó la mutación, no quien casualmente la reproduce. */
    @ColumnInfo(name = "staff_id")
    val staffId: String? = null,
    @ColumnInfo(name = "seq")
    val seq: Long,
    @ColumnInfo(name = "type")
    val type: String, // OPEN_TABLE | ADD_ITEMS | PAY_CASH (espejo EXACTO del server)
    @ColumnInfo(name = "payload_json")
    val payloadJson: String,
    @ColumnInfo(name = "status")
    val status: String = STATUS_PENDING,
    @ColumnInfo(name = "error_code")
    val errorCode: String? = null,
    @ColumnInfo(name = "message")
    val message: String? = null,
    @ColumnInfo(name = "result_json")
    val resultJson: String? = null,
    @ColumnInfo(name = "created_at")
    val createdAt: Long = System.currentTimeMillis(),
    // Q15: NULL on legacy rows; never infer original financial evidence during migration.
    val q15CaptureJson: String? = null,
    val q15InitialResultJson: String? = null,
    val q15ResultJson: String? = null,
    val q15Reason: String? = null,
    val q15DetectedAt: Long? = null,
    val q15ReviewedAt: Long? = null,
    val q15ReviewedBy: String? = null,
    val q15ReviewRole: String? = null,
    val capturedOrderRef: String? = null,
) {
    companion object {
        const val STATUS_PENDING = "PENDING"
        const val STATUS_ACKED = "ACKED"
        const val STATUS_REJECTED = "REJECTED"

        /**
         * Etapa 3 del KDS (spec 2026-09-27 §5): la red de seguridad de una ronda que va EN LÍNEA. Está escrita pero el
         * replay no la manda —y nada detrás de ella sale— hasta que alguien la suelte (falla de red) o la descarte
         * (éxito o rechazo). Si el proceso muere con ella retenida, se suelta en el primer arranque. Estado LOCAL: el
         * servidor nunca lo ve, y no cambia el esquema (`status` es texto).
         */
        const val STATUS_HELD = "HELD"

        /**
         * hz:74e85c6b:D2: un avance de cocina que el SERVIDOR rechazó y el gerente ya marcó resuelto. No se ve ni cuenta en ningún lado, pero a las
         * pantallas que lo guardaron todavía hay que decirles que no ([SyncIntentDao.preparationStatuses]). Se limpia con lo ya confirmado. LOCAL.
         */
        const val STATUS_DISMISSED = "DISMISSED"
    }
}

/**
 * Un intent pendiente reducido a lo que el cajón necesita: el payload y CUÁNDO se
 * encoló. Proyección de Room — no una entidad.
 */
data class SyncIntentPayload(
    @ColumnInfo(name = "payload_json")
    val payloadJson: String,
    @ColumnInfo(name = "created_at")
    val createdAt: Long,
    /** D5 · T: el id del intent. En un `PAY_CASH` (desde B0) ES la llave del cobro, y su venta del cajón es `idDeLaVentaEnEfectivo(id)`. */
    @ColumnInfo(name = "id")
    val id: String = "",
    /** D5 · T: la retención para revisión (Q15). Un `PAY_CASH` retenido no sale solo (`SyncOutbox`): no protege por pareja exacta. */
    @ColumnInfo(name = "q15Reason")
    val q15Reason: String? = null,
)


// Estado global de instalación; no se borra con operaciones ni caché de un venue.
internal const val MAX_SYNC_SEQUENCE = 2_147_483_647L
internal const val CREATE_SYNC_SEQUENCE_SQL = "CREATE TABLE IF NOT EXISTS pos_sync_sequence_state (id INTEGER NOT NULL, last_seq INTEGER NOT NULL, PRIMARY KEY(id))"
internal const val SEED_SYNC_SEQUENCE_SQL = "INSERT OR IGNORE INTO pos_sync_sequence_state (id, last_seq) SELECT 1, COALESCE(MAX(seq), 0) FROM pos_sync_intents"
internal const val READ_SYNC_SEQUENCE_SQL = "SELECT last_seq FROM pos_sync_sequence_state WHERE id = 1"
internal const val ADVANCE_SYNC_SEQUENCE_SQL = "UPDATE pos_sync_sequence_state SET last_seq = MAX(last_seq, :floor) WHERE id = 1"
internal const val FIND_SYNC_INTENT_SQL = "SELECT * FROM pos_sync_intents WHERE id = :id"
internal const val FIND_SYNC_INTENT_FOR_VENUE_SQL = "SELECT * FROM pos_sync_intents WHERE venue_id = :venueId AND id = :id"
internal const val MAX_SYNC_INTENT_SQL = "SELECT COALESCE(MAX(seq), 0) FROM pos_sync_intents"
internal const val RESOLVE_SYNC_INTENT_SQL = "UPDATE pos_sync_intents SET status = :status, error_code = :errorCode, message = :message, result_json = :resultJson WHERE id = :id"

@Entity(tableName = "pos_sync_sequence_state")
data class SyncSequenceStateEntity(
    @PrimaryKey val id: Int = 1,
    @ColumnInfo(name = "last_seq") val lastSeq: Long,
)

/**
 * 19-oct (mesa sin red retenida): un PAY_CASH de ESTA cola, en espera normal (PENDING) y con su captura, ya no retiene a su
 * OPEN/ADD: va detrás por FIFO y la mesa se esperaba a sí misma para siempre. hz:d4a69b04:D1: el rechazado tampoco; lo resuelve una
 * persona y detenía la cola entera. Siguen reteniendo el que está en vuelo (HELD) y el historial sin captura (dudoso). La diferencia de
 * precio se ve al confirmar el cobro (`ConciliacionDelCobro`).
 */
internal const val Q16_COBRO_QUE_RETIENE = "status NOT IN ('ACKED','REJECTED') AND NOT (status='PENDING' AND q15CaptureJson IS NOT NULL)"

// hz:d4a69b04:D1: el SQL sólo acota; cuáles detienen a su ronda lo dice `losQueSubenSolos`, la misma regla del cierre de caja.
internal const val Q16_COBROS_SIN_SUBIR_SQL = "SELECT * FROM pending_payments WHERE venueId=:venueId AND syncStatus!='SYNCED'"
internal const val Q16_COBROS_DE_MESAS_SQL = "SELECT DISTINCT capturedOrderRef FROM pos_sync_intents WHERE venue_id=:venueId AND capturedOrderRef IN (:refs) AND type='PAY_CASH' AND $Q16_COBRO_QUE_RETIENE"
internal const val Q16_HAY_COBRO_DE_MESAS_SQL = "SELECT EXISTS(SELECT 1 FROM pos_sync_intents WHERE venue_id=:venueId AND type='PAY_CASH' AND $Q16_COBRO_QUE_RETIENE)"

@Dao
interface SyncIntentDao {
    /** Los cobros de la cola de cobros que todavía no suben: los de las cuentas [refs], o los de toda la sucursal. */
    @Query("$Q16_COBROS_SIN_SUBIR_SQL AND capturedOrderRef IN (:refs)")
    suspend fun cobrosSinSubirQ16(venueId: String, refs: List<String>): List<PendingPaymentEntity>
    @Query(Q16_COBROS_SIN_SUBIR_SQL)
    suspend fun cobrosSinSubirQ16(venueId: String): List<PendingPaymentEntity>
    /** Las cuentas de [refs] con un cobro de Mesas que las detiene ([Q16_COBRO_QUE_RETIENE]). */
    @Query(Q16_COBROS_DE_MESAS_SQL)
    suspend fun cobrosDeMesasQueRetienenQ16(venueId: String, refs: List<String>): List<String>
    @Query(Q16_HAY_COBRO_DE_MESAS_SQL)
    suspend fun hayCobroDeMesasQueRetieneQ16(venueId: String): Boolean

    @Query(SEED_SYNC_SEQUENCE_SQL)
    suspend fun seedSequenceState()

    @Query(READ_SYNC_SEQUENCE_SQL)
    suspend fun sequenceState(): Long?

    @Query(ADVANCE_SYNC_SEQUENCE_SQL)
    suspend fun advanceSequenceState(floor: Long): Int

    @Query(FIND_SYNC_INTENT_SQL)
    suspend fun findById(id: String): SyncIntentEntity?

    @Query(FIND_SYNC_INTENT_FOR_VENUE_SQL)
    suspend fun findForVenue(venueId: String, id: String): SyncIntentEntity?

    /** Debe resolver y conservar el piso en el mismo commit; el replay notifica después. */
    @androidx.room.Transaction
    suspend fun resolveStaleSequence(
        id: String, venueId: String, sentSeq: Long, latestSeq: Long?,
        errorCode: String?, message: String?, resultJson: String?,
    ) {
        require(errorCode == "STALE_DEVICE_SEQUENCE")
        val row = requireNotNull(findById(id)) { "No se encontró el intent enviado" }
        require(row.venueId == venueId && row.seq == sentSeq && row.status == SyncIntentEntity.STATUS_PENDING) {
            "El rechazo no corresponde al intent pendiente enviado"
        }
        if (latestSeq != null) {
            require(latestSeq in 0L..MAX_SYNC_SEQUENCE && latestSeq >= sentSeq)
            seedSequenceState()
            check(advanceSequenceState(latestSeq) == 1) { "No se pudo guardar el piso de secuencia" }
        }
        resolve(id, SyncIntentEntity.STATUS_REJECTED, errorCode, message, resultJson)
        if(row.type == "PAY_CASH") {
            check(registrarResultadoQ15(venueId,id,com.avoqado.pos.payment.data.ConciliacionDelCobro.RESULTADO_NO_COMPROBADO,null,System.currentTimeMillis())==1)
        }
    }

    @androidx.room.Transaction
    suspend fun resolverCobroQ15(id: String, venueId: String, sentSeq: Long, status: String,
        errorCode: String?, message: String?, resultJson: String?, motivo: String?, economicJson: String?, ahora: Long) {
        require(status == SyncIntentEntity.STATUS_ACKED || status == SyncIntentEntity.STATUS_REJECTED)
        val row = requireNotNull(findById(id)) { "No se encontró el cobro original" }
        require(row.venueId == venueId && row.seq == sentSeq && row.type == "PAY_CASH") { "El resultado no corresponde al cobro original" }
        if (row.status == SyncIntentEntity.STATUS_ACKED) return
        require(row.status == SyncIntentEntity.STATUS_PENDING || row.status == SyncIntentEntity.STATUS_HELD || row.status == SyncIntentEntity.STATUS_REJECTED)
        resolve(id,status,errorCode,message,resultJson)
        check(registrarResultadoQ15(venueId,id,motivo,economicJson,ahora) == 1) { "No se pudo conservar el resultado del cobro" }
    }

    @Query(Q15_INTENT_RESULT_SQL)
    suspend fun registrarResultadoQ15(venueId: String, id: String, motivo: String?, resultadoJson: String?, ahora: Long): Int
    @Query(Q15_INTENT_HOLD_SQL)
    suspend fun retenerIntentQ15(venueId: String, id: String, motivo: String, ahora: Long): Int

    @Query(Q16_INTENT_RELEASE_SQL)
    suspend fun soltarRetenidoSqlQ16(venueId: String, id: String): Int
    /** Bajo el mismo candado que las capturas (como `soltarVentaSinRedQ16` de mostrador). */
    suspend fun soltarRetenidoQ16(venueId: String, id: String): Int =
        com.avoqado.pos.core.data.sync.AdmisionDePrecioQ16.write(venueId) { soltarRetenidoSqlQ16(venueId, id) }

    @Query(INTENTS_SIN_RESOLVER_SQL)
    suspend fun sinResolver(venueId: String): List<IntentSinResolver>
    @Query(CANCELADAS_Y_SEPARADAS_SQL)
    suspend fun canceladasYSeparadas(venueId: String): List<IntentSinResolver>
    @Query(FILAS_SIN_RESOLVER_SQL)
    suspend fun filasSinResolver(venueId: String): List<FilaSinResolver>
    @Query(CAMBIOS_DE_TIPO_SQL)
    suspend fun cambiosDeTipo(venueId: String): List<FilaConSecuencia>

    @Query(FILAS_DESDE_SQL)
    suspend fun filasDesde(venueId: String, desde: Long): List<FilaConSecuencia>

    @Query("SELECT * FROM cached_payloads WHERE venue_id = :venueId AND cache_key IN (:keys) LIMIT 100")
    suspend fun preparationBefore(venueId: String, keys: List<String>): List<CachedPayloadEntity>
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun savePreparationSnapshots(snapshots: List<CachedPayloadEntity>)

    /**
     * D16 (hz:0c7658c1:D16): abrir una mesa sin red es UNA escritura. La fila `OPEN_TABLE` y la tarjeta del plano guardado
     * ([tarjeta], `cached_payloads`) entran juntas o ninguna: si la app muere a la mitad, no queda una apertura en la cola con la
     * mesa libre en el plano. Separar sin red (`SPLIT_ORDER`, hz:14c40593:D4) también crea una cuenta: igual.
     */
    @androidx.room.Transaction
    suspend fun insertWithNextSeqYTarjeta(entity: SyncIntentEntity, tarjeta: CachedPayloadEntity): Long {
        require(entity.type in com.avoqado.pos.core.data.sync.SyncOutbox.CREAN_CUENTA)
        val seq = insertWithNextSeqTransactionQ16(entity)
        savePreparationSnapshots(listOf(tarjeta))
        return seq
    }

    /** Intent and its optimistic progress survive together, including a process killed after the commit. */
    @androidx.room.Transaction
    suspend fun insertPreparationWithNextSeq(entity: SyncIntentEntity, snapshots: List<CachedPayloadEntity>): Long {
        require(entity.type == "KDS_ITEM_PROGRESS" && entity.status == SyncIntentEntity.STATUS_PENDING)
        com.avoqado.pos.kds.domain.validatePreparationSnapshots(entity.id, entity.venueId, entity.staffId, snapshots)
        snapshots.singleOrNull { it.cacheKey == "preparation:${entity.venueId}:delivery:${entity.id}" }?.let { record ->
            val job = com.avoqado.pos.kds.domain.PreparationPeerProtocol.json.decodeFromString<com.avoqado.pos.kds.domain.PreparationDeliveryJob>(record.json)
            val keys = job.commands.flatMap { it.items }.map { "preparation:${entity.venueId}:${it.stableKey}" }
            if (keys.isNotEmpty()) com.avoqado.pos.kds.domain.validatePreparationPredecessors(job, snapshots, preparationBefore(entity.venueId, keys))
        }
        seedSequenceState()
        val saved = requireNotNull(sequenceState())
        val retained = maxSeq()
        check(saved in 0L..MAX_SYNC_SEQUENCE && retained in 0L..MAX_SYNC_SEQUENCE) { "Se corrompió la secuencia del dispositivo" }
        val floor = maxOf(saved, retained)
        check(floor in 0L until MAX_SYNC_SEQUENCE) { "Se agotó o corrompió la secuencia del dispositivo" }
        val seq = floor + 1
        check(insert(entity.copy(seq = seq)) != -1L) { "Esta acción ya fue guardada" }
        savePreparationSnapshots(snapshots)
        check(advanceSequenceState(seq) == 1) { "No se pudo guardar la secuencia del dispositivo" }
        return seq
    }

    @Query("SELECT * FROM pos_sync_intents WHERE venue_id = :venueId AND id IN (:ids)")
    suspend fun preparationStatusesSql(venueId: String, ids: List<String>): List<SyncIntentEntity>
    /** Para la cocina, un rechazo marcado resuelto sigue siendo un rechazo. */
    suspend fun preparationStatuses(venueId: String, ids: List<String>): List<SyncIntentEntity> = preparationStatusesSql(venueId, ids)
        .map { if (it.status == SyncIntentEntity.STATUS_DISMISSED) it.copy(status = SyncIntentEntity.STATUS_REJECTED) else it }
    /** IGNORE: el mismo intent nunca se encola dos veces (dedup local). */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSqlQ16(entity: SyncIntentEntity): Long
    suspend fun insert(entity: SyncIntentEntity): Long = if (entity.type == "PAY_CASH")
        com.avoqado.pos.core.data.sync.AdmisionDePrecioQ16.write(entity.venueId) { insertSqlQ16(entity) }
        else insertSqlQ16(entity)

    /**
     * Asigna seq desde el estado durable e inserta en UNA transacción, para
     * que dos enqueues casi simultáneos no lean el mismo max y colisionen el
     * seq (lo que desordenaría el replay: un ADD_ITEMS podría ordenarse antes
     * de su OPEN_TABLE). @Transaction serializa el par. Devuelve el seq usado.
     */
    suspend fun insertWithNextSeq(entity: SyncIntentEntity): Long = if (entity.type == "PAY_CASH")
        com.avoqado.pos.core.data.sync.AdmisionDePrecioQ16.write(entity.venueId) { insertWithNextSeqTransactionQ16(entity) }
        else insertWithNextSeqTransactionQ16(entity)
    @androidx.room.Transaction
    suspend fun insertWithNextSeqTransactionQ16(entity: SyncIntentEntity): Long {
        // El mismo UUID conserva todos sus datos y su secuencia.
        findById(entity.id)?.let { return it.seq }
        seedSequenceState()
        val saved = requireNotNull(sequenceState())
        val retained = maxSeq()
        check(saved in 0L..MAX_SYNC_SEQUENCE && retained in 0L..MAX_SYNC_SEQUENCE) { "Se corrompió la secuencia del dispositivo" }
        val floor = maxOf(saved, retained)
        check(floor in 0L until MAX_SYNC_SEQUENCE) { "Se agotó o corrompió la secuencia del dispositivo" }
        val seq = floor + 1
        check(insert(entity.copy(seq = seq)) != -1L) { "No se pudo insertar el intent" }
        check(advanceSequenceState(seq) == 1) { "No se pudo guardar la secuencia del dispositivo" }
        return seq
    }

    /** Lo que falta mandar, CON las rondas retenidas: el replay corta antes de la primera (barrera FIFO). */
    @Query("SELECT * FROM pos_sync_intents WHERE venue_id = :venueId AND status IN ('${SyncIntentEntity.STATUS_PENDING}', '${SyncIntentEntity.STATUS_HELD}') ORDER BY seq ASC LIMIT :limit")
    suspend fun pendingFifo(venueId: String, limit: Int = 50): List<SyncIntentEntity>

    /** Negotiated lanes share the global seq, but each keeps its own held/retry barrier. */
    @Query("SELECT * FROM pos_sync_intents WHERE venue_id = :venueId AND status IN ('PENDING', 'HELD') AND ((:preparationLane = 1 AND type = 'KDS_ITEM_PROGRESS') OR (:preparationLane = 0 AND type != 'KDS_ITEM_PROGRESS')) AND seq > :despuesDe ORDER BY seq ASC LIMIT :limit")
    suspend fun pendingFifoLane(venueId: String, preparationLane: Boolean, limit: Int = 50, despuesDe: Long = -1): List<SyncIntentEntity>

    /** La ronda en vuelo falló por red: vuelve a la cola como un intent cualquiera. */
    @Query("UPDATE pos_sync_intents SET status = '${SyncIntentEntity.STATUS_PENDING}' WHERE id = :id AND status = '${SyncIntentEntity.STATUS_HELD}'")
    suspend fun soltar(id: String): Int

    /** La ronda llegó (o el servidor la rechazó): su red de seguridad sobra. Nunca borra un ACKED ni un REJECTED. */
    @Query("DELETE FROM pos_sync_intents WHERE id = :id AND type!='PAY_CASH' AND q15CaptureJson IS NULL AND q15Reason IS NULL AND status IN ('${SyncIntentEntity.STATUS_PENDING}', '${SyncIntentEntity.STATUS_HELD}')")
    suspend fun descartar(id: String): Int

    /** Primer arranque del proceso: lo que siga retenido es de un proceso que murió a medio envío. */
    @Query("UPDATE pos_sync_intents SET status = '${SyncIntentEntity.STATUS_PENDING}' WHERE status = '${SyncIntentEntity.STATUS_HELD}'")
    suspend fun soltarRetenidos(): Int

    @Query("SELECT COUNT(*) FROM pos_sync_intents WHERE venue_id = :venueId AND status = 'PENDING'")
    suspend fun pendingCount(venueId: String): Int

    /**
     * Rondas retenidas (Task 7 review, 2026-09-28): las guardas de logout/cambio de sucursal deben
     * ver una ronda en vuelo como trabajo pendiente — no cuenta en el badge visible ([pendingCount]),
     * pero SÍ debe bloquear salir de la sesión (`blockingWorkCount`).
     */
    @Query("SELECT COUNT(*) FROM pos_sync_intents WHERE venue_id = :venueId AND status = '${SyncIntentEntity.STATUS_HELD}'")
    suspend fun heldCount(venueId: String): Int

    /** hz:45c542ef:D4: lo que hizo [staffId] y todavía va a salir solo. Lo rechazado no: lo resuelve un gerente con su sesión. */
    @Query("SELECT COUNT(*) FROM pos_sync_intents WHERE venue_id = :venueId AND staff_id = :staffId AND status IN ('${SyncIntentEntity.STATUS_PENDING}', '${SyncIntentEntity.STATUS_HELD}')")
    suspend fun porSubirDe(venueId: String, staffId: String): Int

    /**
     * Los payloads de un tipo que siguen esperando a reproducirse, **con la hora en
     * que se encolaron**. Lo usa el cajón para saber qué ventas en efectivo el server
     * todavía no puede conocer — ver `PendingCashSales`. Devuelve el JSON crudo: quien
     * pregunta sabe qué campo necesita, y así no hay que deserializar 14 formas
     * distintas de payload.
     *
     * 🔴 `created_at` viaja porque el cajón tiene que ACOTAR a la ventana de su caja: un
     * `PAY_CASH` atorado del turno anterior no puede protegerle una venta a la caja de
     * hoy. La consulta sólo TRAE el dato; quién queda dentro de la ventana lo decide
     * `PendingCashSales`, en Kotlin, que es donde los tests lo fijan.
     */
    @Query("SELECT id, payload_json, created_at, q15Reason FROM pos_sync_intents WHERE venue_id = :venueId AND status = 'PENDING' AND type = :type")
    suspend fun pendingPayloads(venueId: String, type: String): List<SyncIntentPayload>

    /** Cuenta con nombre (Codex r6 #5, r7): [APERTURAS_CON_NOMBRE_CONFIRMADAS_SQL]. */
    @Query(APERTURAS_CON_NOMBRE_CONFIRMADAS_SQL)
    suspend fun aperturasConNombreConfirmadas(venueId: String, desdeSeq: Long, tope: Int): List<AperturaConfirmadaFila>

    @Query(Q15_HISTORY_COUNT_SQL)
    fun observarRevisionesQ15(venueId:String,revisadas:Boolean,busqueda:String):kotlinx.coroutines.flow.Flow<Int>

    @Query(REJECTED_COUNT_SQL)
    suspend fun rejectedCount(venueId: String): Int

    /** Cuarentena: intents rechazados, más recientes primero, para la pantalla de resolución. */
    @Query("SELECT * FROM pos_sync_intents WHERE venue_id = :venueId AND status = 'REJECTED' AND q15Reason IS NULL ORDER BY created_at DESC")
    suspend fun rejectedIntents(venueId: String): List<SyncIntentEntity>

    /** El gerente descartó un rechazo tras resolverlo manualmente. */
    @Query(Q15_INTENT_DISMISS_SQL)
    suspend fun dismiss(id: String)

    /** hz:74e85c6b:D2: lo mismo sobre un avance de cocina ([SyncIntentEntity.STATUS_DISMISSED]). */
    @Query("UPDATE pos_sync_intents SET status = 'DISMISSED' WHERE id = :id AND status = 'REJECTED'")
    suspend fun esconderAvance(id: String)

    /** El estado de UN intent, en vivo. Lo mira la pantalla de resultado de un cobro encolado. */
    @Query("SELECT status FROM pos_sync_intents WHERE id = :id")
    fun observarEstado(id: String): kotlinx.coroutines.flow.Flow<String?>

    @Query(MAX_SYNC_INTENT_SQL)
    suspend fun maxSeq(): Long

    @Query(RESOLVE_SYNC_INTENT_SQL)
    suspend fun resolve(id: String, status: String, errorCode: String?, message: String?, resultJson: String?)

    /** ACKED (y avances ya resueltos) viejos se limpian; PENDING/REJECTED jamás se borran automáticos. */
    @Query(Q15_INTENT_TTL_SQL)
    suspend fun deleteOldAcked(olderThan: Long)
}
