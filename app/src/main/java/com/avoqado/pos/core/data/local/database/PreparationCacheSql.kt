package com.avoqado.pos.core.data.local.database

/**
 * Private delivery records are written by PreparationPeerProtocol.json, compact with defaults.
 * Android 26–32 system SQLite may lack JSON1. Search exact serialized scalar tokens instead;
 * quotes inside user text are escaped, and cannot act as these top-level job fields.
 * Full JSON decoding still validates every selected record before any delivery/print action.
 */
object PreparationCacheSql {
    private const val SCOPE = "venue_id = :venueId AND cache_key >= :prefix AND cache_key < (:prefix || char(65535))"
    private const val PAPER = "(instr(json, '\"paperState\":\"QUEUED\"') > 0 OR instr(json, '\"paperState\":\"PRINTING\"') > 0 OR instr(json, '\"paperState\":\"FAILED\"') > 0 OR instr(json, '\"paperState\":\"UNCERTAIN\"') > 0 OR instr(json, '\"paperState\":\"REVIEW\"') > 0)"
    const val DELIVERIES = "SELECT * FROM cached_payloads WHERE $SCOPE AND cache_key > :after AND instr(json, '\"done\":true') = 0 ORDER BY cache_key ASC LIMIT 50"
    const val PAPER_COUNT = "SELECT COUNT(*) FROM cached_payloads WHERE $SCOPE AND $PAPER"
    const val PAPER_PAGE = "SELECT * FROM cached_payloads WHERE $SCOPE AND cache_key > :after AND $PAPER ORDER BY cache_key ASC LIMIT 21"
    /**
     * hz:74e85c6b:D2: los avances recibidos de otros aparatos ([prefix] = `preparation:<sucursal>:receipt:`), por su hora de llegada.
     * `:contiene` = un pedazo exacto del JSON, como arriba; vacío = todos.
     */
    const val RECEIPTS_SINCE = "SELECT * FROM cached_payloads WHERE $SCOPE AND updated_at >= :desde AND instr(json, :contiene) > 0"
    const val PURGE_RECEIPTS = "DELETE FROM cached_payloads WHERE $SCOPE AND updated_at < :antesDe"
    private const val LINES = "$SCOPE AND instr(json, '\"base\":{') > 0 AND instr(json, :orderToken) > 0 AND (instr(json, '\"draftRoundKey\":') = 0 OR instr(json, '\"draftRoundKey\":null') > 0)"
    const val LINE_COUNT = "SELECT COUNT(*) FROM cached_payloads WHERE $LINES"
    const val LINE_PAGE = "SELECT * FROM cached_payloads WHERE $LINES AND cache_key > :after ORDER BY cache_key ASC LIMIT 51"
    /** Los avances que siguen sin resolver en la cola, de cualquier sucursal. */
    const val UNRESOLVED = "SELECT payload_json FROM pos_sync_intents WHERE type = 'KDS_ITEM_PROGRESS' AND status != 'ACKED'"
    // Toda línea se escribe con su id primero: `{"base":{"id":"…`. Sin JSON1, de ahí salen su id y su renglón.
    private const val LINE_ID = "substr(json, 16, instr(substr(json, 16), '\"') - 1)"
    private const val EXTERNAL = "substr(json, instr(json, '\"externalId\":\"') + 14)"
    private const val LINE_EXTERNAL = "substr($EXTERNAL, 1, instr($EXTERNAL, '\"') - 1)"
    /**
     * hz:9a3fa1e1:D1: lo que se guardó para liberar sin red y nadie ha tocado desde `:antesDe`, de cualquier sucursal: la página del SERVIDOR
     * y la línea que el SERVIDOR ya confirmó. Con internet, al abrir la cuenta se vuelve a guardar. Una línea se queda si trae avances (aunque
     * ya estén confirmados), si es `local:` (una ronda o una comanda del WiFi que el SERVIDOR no ha confirmado aquí) o si su id o su renglón
     * están en `:sinResolver` ([UNRESOLVED]): el avance rechazado ya no viene en la línea. Entregas, recibos y capacidades no empiezan con
     * `base`: no entran.
     */
    const val PURGE_OLD = "DELETE FROM cached_payloads WHERE updated_at < :antesDe AND (cache_key GLOB 'preparation_page:*' OR cache_key GLOB 'preparation:*' AND substr(json, 1, 15) = '{\"base\":{\"id\":\"' AND substr(json, 16, 6) != 'local:' AND instr(json, '\"effects\":[{') = 0 AND $LINE_ID NOT IN (:sinResolver) AND $LINE_EXTERNAL NOT IN (:sinResolver))"
}
