package com.avoqado.pos.printing.routing

import kotlinx.serialization.Serializable

/**
 * PRINT_STATIONS — request DTOs for the client → server print-job replica + heartbeat.
 *
 * The gateway replicates its DURABLE local outbox to the server (visibility / audit /
 * alerts) — the server is NOT on the critical path. Dedupe is tenant-scoped by
 * (venueId, eventId, reason, seq) on the server; `id` is created by the gateway.
 */
@Serializable
data class PrintJobDto(
    /** Globally-unique id created by the gateway (not the server). */
    val id: String,
    /** Causal id of the mutation → the real dedupe key. */
    val eventId: String,
    val reason: String, // ORIGINAL | ADDITION | CANCEL | REPRINT
    val seq: Int = 1,
    val type: String, // KITCHEN_TICKET | RECEIPT | EXPO | TEST | CASH_CLOSE
    val status: String, // QUEUED | SENT | DONE | UNCERTAIN | OPERATOR_CONFIRMED | FAILED
    val stationId: String? = null,
    val printerId: String? = null,
    val gatewayTerminalId: String? = null,
    val originTerminalId: String? = null,
    val orderId: String? = null,
    val orderItemIds: List<String> = emptyList(),
    val attempts: Int = 0,
    val error: String? = null,
)

@Serializable
data class SyncPrintJobsRequest(
    /** This device's id — the server accepts the replica ONLY from the venue's designated gateway. */
    val terminalId: String,
    val jobs: List<PrintJobDto>,
)

/**
 * `POST print-jobs/sync` ack (`print.mobile.service.ts` → `syncPrintJobs`). Was `Any` on
 * [com.avoqado.pos.core.data.network.ApiService] — kotlinx.serialization has no built-in
 * serializer for a bare `Any` (no `@Serializable`, no contextual/polymorphic registration in
 * `NetworkModule.provideJson`), so the Retrofit converter would fail to resolve a deserializer
 * for the response BEFORE the body is even parsed. Grep-confirmed nobody called
 * `syncPrintJobs`/`gatewayHeartbeat` before Task 16 («la libreta»), so this never surfaced.
 */
@Serializable
data class SyncPrintJobsResult(
    val upserted: Int = 0,
    val errors: Int = 0,
    val newlyFailed: Int = 0,
    /** false = el server DESCARTÓ el lote en silencio (este terminalId no es el gateway del venue). */
    val registered: Boolean = false,
)

@Serializable
data class SyncPrintJobsResponse(
    val success: Boolean = true,
    val data: SyncPrintJobsResult = SyncPrintJobsResult(),
)

@Serializable
data class PrinterStatusReport(
    val printerId: String,
    val status: String, // ONLINE | OFFLINE | PAPER_LOW | PAPER_OUT | ERROR
)

@Serializable
data class GatewayHeartbeatRequest(
    val terminalId: String,
    val address: String? = null,
    val printers: List<PrinterStatusReport> = emptyList(),
)

/**
 * Respuesta del latido del gateway.
 *
 * 🔴 El `ApiService` lo declaraba como `Any`, que kotlinx.serialization **no puede
 * deserializar**: la llamada habría reventado en cuanto alguien la usara. Es el mismo defecto que
 * ya se cazó en `syncPrintJobs`, y sobrevivió porque nadie llamaba a este endpoint.
 */
@Serializable
data class GatewayHeartbeatResponse(
    val success: Boolean = true,
    val data: GatewayHeartbeatResult = GatewayHeartbeatResult(),
)

@Serializable
data class GatewayHeartbeatResult(
    /** `false` = este aparato NO es el gateway designado del venue: el servidor descarta el latido. */
    val registered: Boolean = false,
    val printersUpdated: Int = 0,
)

/** PUT mobile/venues/{venueId}/kitchen-pending — la lista COMPLETA de comandas que este aparato debe; vacía = ya no debe nada. */
@Serializable
data class ComandasPendientesRequest(val deviceId: String, val rev: Long, val stations: List<EstacionQueDebe>)

@Serializable
data class EstacionQueDebe(val station: String, val total: Int, val cause: String?, val tickets: List<ComandaQueFalta>)

/** [ageSeconds]: hace cuánto falló. La hora la calcula el SERVIDOR: un aparato con el reloj mal puesto no miente. */
@Serializable
data class ComandaQueFalta(val orderNumber: String, val place: String?, val ageSeconds: Long, val items: List<RenglonQueFalta>)

@Serializable
data class RenglonQueFalta(val name: String, val quantity: Int)

@Serializable
data class ComandasPendientesResponse(val success: Boolean = true, val data: ComandasPendientesResult = ComandasPendientesResult())

/** `accepted = false`: el SERVIDOR ya tenía una lista más nueva de este aparato, la [rev]. */
@Serializable
data class ComandasPendientesResult(val accepted: Boolean = false, val rev: Long = 0)

/**
 * POST mobile/venues/{venueId}/printers/{printerId}/observed — «la impresora que se encuentra sola».
 * `previousAddress` es la dirección que la tablet tenía del servidor: el servidor sólo la cambia si sigue siendo ésa.
 */
@Serializable
data class ImpresoraObservadaRequest(
    val previousAddress: String,
    val address: String,
    val stableKey: String? = null,
)

@Serializable
data class ImpresoraObservadaResponse(val success: Boolean = true, val data: ImpresoraObservadaResult? = null)

@Serializable
data class ImpresoraObservadaResult(
    val updated: Boolean = false,
    /** ACTUALIZADA · SIN_CAMBIOS · DIRECCION_YA_CAMBIO · OTRA_IDENTIDAD */
    val motivo: String? = null,
    val address: String? = null,
    val stableKey: String? = null,
)
