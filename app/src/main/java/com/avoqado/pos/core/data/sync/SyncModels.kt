package com.avoqado.pos.core.data.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import com.avoqado.pos.core.data.local.database.MAX_SYNC_SEQUENCE

/**
 * Contrato del replay offline — espejo EXACTO por nombre del server
 * (avoqado-server src/services/mobile/sync.mobile.service.ts, Corte D).
 */

/** Tipos de intent soportados. Se replican por nombre EXACTO. */
object SyncIntentTypes {
    const val OPEN_TABLE = "OPEN_TABLE"
    const val ADD_ITEMS = "ADD_ITEMS"
    const val PAY_CASH = "PAY_CASH"
    const val APPLY_SERVICE_CHARGE = "APPLY_SERVICE_CHARGE"
    /** Etapa 3 del KDS (3.4): la caja imprimió la comanda en papel de respaldo (`action = FALLBACK_PRINTED`). */
    const val KDS_TICKET_MARK = "KDS_TICKET_MARK"
    const val KDS_ITEM_PROGRESS = "KDS_ITEM_PROGRESS"
}

/** Códigos de rechazo estructurados del reducer. */
object SyncErrorCodes {
    const val UNKNOWN_INTENT_TYPE = "UNKNOWN_INTENT_TYPE"
    const val INVALID_PAYLOAD = "INVALID_PAYLOAD"
    const val FEATURE_LOCKED = "FEATURE_LOCKED"
    const val TABLE_OWNED_BY_OTHER = "TABLE_OWNED_BY_OTHER"
    const val BUSINESS_RULE = "BUSINESS_RULE"
}

@Serializable
data class SyncIntentWire(
    /** UUID generado en el dispositivo = idempotencyKey del server. */
    val id: String,
    /** Secuencia monotónica por dispositivo (orden de replay). */
    val seq: Long,
    val type: String,
    val payload: JsonObject,
    /** Actor original; null únicamente para filas creadas por clientes viejos. */
    val staffId: String? = null,
    /** Reloj local al crear el intent (informativo — NUNCA ordena). */
    val createdAtLocal: Long,
)

@Serializable
data class SyncIntentsRequest(
    val deviceId: String,
    val intents: List<SyncIntentWire>,
)

@Serializable
data class SyncAck(
    val id: String,
    val status: String, // ACKED | REJECTED | RETRY
    val errorCode: String? = null,
    val message: String? = null,
    val result: JsonObject? = null,
    /** Local observation context. Never part of the server contract. */
    @Transient val contextoDeSesion: Long? = null,
    val details: JsonObject? = null,
    /** El tipo de la fila que confirma ([SyncIntentTypes]). Lo pone la cola al avisar; el servidor no lo manda. */
    @Transient val tipo: String? = null,
    /** De un `UPDATE_DETAILS`, las llaves de su cuenta (la de aquí y la del SERVIDOR): un rechazo puede llegar sin decir de cuál era. Vacía = no se supo. */
    @Transient val cuentas: Set<String> = emptySet(),
) {
    /** Sólo el batch enviado y la identidad de su petición pueden aportar el piso. */
    fun latestSeqFor(
        sentId: String, sentSeq: Long, rowVenueId: String, sentVenueId: String,
        sentDeviceId: String, currentDeviceId: String,
    ): Long? {
        if (status != "REJECTED" || errorCode != "STALE_DEVICE_SEQUENCE" || id != sentId ||
            rowVenueId != sentVenueId || sentDeviceId.isBlank() || sentDeviceId != currentDeviceId) return null
        val raw = details?.get("latestSeq") as? JsonPrimitive ?: return null
        if (raw.isString) return null
        val numeric = raw.doubleOrNull ?: return null
        if (!numeric.isFinite() || numeric < 0 || numeric > MAX_SYNC_SEQUENCE || numeric % 1.0 != 0.0) return null
        val value = numeric.toLong() // Exacto: ya está acotado al entero de 32 bits del servidor.
        return value.takeIf { it >= sentSeq }
    }

    val isAcked: Boolean get() = status == "ACKED"

    /** Condición TRANSITORIA (conflicto de versión, etc.): el intent se queda
     *  PENDING y se reintenta — NO es un rechazo terminal, NO va a cuarentena. */
    val isRetry: Boolean get() = status == "RETRY"

    /**
     * hz:f9598584:D1: un avance de cocina que espera su comanda sin detener a los de atrás: el SERVIDOR lo anotó y lo reconocerá al
     * volver. Un servidor viejo no manda la marca: ahí un RETRY sigue cortando la cola (seguir rechazaría éste por secuencia repetida).
     */
    val esperaSolo: Boolean get() = isRetry && (details?.get("waitsAlone") as? JsonPrimitive)?.booleanOrNull == true
}

@Serializable
data class SyncIntentsResponse(
    val success: Boolean = true,
    val data: List<SyncAck> = emptyList(),
)

/** Una cuenta que este aparato creó sin red y el SERVIDOR ya registró: su id [local] ahora es [real]. */
internal data class CuentaNacida(val local: String, val real: String, val folio: String?, val version: Int)

/**
 * hz:14c40593:D4: qué cuenta nació con un acuse: la mesa que se abrió sin red (`localOrderId` → `orderId`) o la que se separó
 * (`newLocalOrderId` → `createdOrderId`). null = ninguna.
 */
internal fun cuentaNacida(result: JsonObject?): CuentaNacida? {
    fun texto(campo: String) = (result?.get(campo) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    fun nacida(local: String, real: String, folio: String, version: String): CuentaNacida? {
        return CuentaNacida(texto(local) ?: return null, texto(real) ?: return null, texto(folio), texto(version)?.toIntOrNull() ?: 1)
    }
    return nacida("newLocalOrderId", "createdOrderId", "createdOrderNumber", "createdVersion")
        ?: nacida("localOrderId", "orderId", "orderNumber", "version")
}
