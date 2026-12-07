package com.avoqado.pos.reservations.data

import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.reservations.data.model.CancelReservationRequest
import com.avoqado.pos.reservations.data.model.CreateReservationRequest
import com.avoqado.pos.reservations.data.model.ProductStaffContract
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationAvailabilitySlot
import com.avoqado.pos.reservations.data.model.ReservationFilters
import com.avoqado.pos.reservations.data.model.ReservationListResponse
import com.avoqado.pos.reservations.data.model.ReservationSettingsContract
import com.avoqado.pos.reservations.data.model.RescheduleRequest
import com.avoqado.pos.reservations.data.model.UndoNoShowPlan
import com.avoqado.pos.reservations.data.model.UndoNoShowResult
import com.avoqado.pos.reservations.data.model.UpdateReservationRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import com.avoqado.pos.core.data.network.leerCancelable
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

@Singleton
class ReservationApi @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
    @Named("apiBaseUrl") private val baseUrlProvider: () -> String,
) {
    private val tag = "📅Res"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; isLenient = true }
    private val jsonMedia = "application/json".toMediaType()

    /** [venueId] para lo que es de OTRA sucursal (un aviso de la franja); si no, la de la sesión. */
    private fun base(venueId: String? = null): String? {
        val v = venueId ?: secureStorage.venueId ?: return null
        return "${baseUrlProvider()}/dashboard/venues/$v/reservations"
    }

    /**
     * Slots REALMENTE reservables del día (el server aplica horario de
     * operación, intervalo, pacing y aviso mínimo). El picker de Crear cita
     * los consume para no ofrecer horas imposibles.
     */
    suspend fun availability(
        date: String,
        durationMin: Int?,
        productId: String? = null,
        staffId: String? = null,
        includeFull: Boolean = false,
        windowSemantics: String? = null,
    ): Result<List<ReservationAvailabilitySlot>> = call {
        val params = buildList {
            add("date=$date")
            durationMin?.let { add("duration=$it") }
            productId?.let {
                add("productId=$it")
                if (windowSemantics == "base") add("productIds=$it")
            }
            staffId?.let { add("staffId=$it") }
            if (includeFull) add("includeFull=true")
            windowSemantics?.let { add("windowSemantics=$it") }
        }.joinToString("&")
        Request.Builder().url("${base() ?: error("No venue")}/availability?$params").get().build()
    }.mapCatching { body ->
        val obj = json.parseToJsonElement(body) as? JsonObject ?: error("Unexpected availability shape")
        val arr = obj["slots"] as? JsonArray ?: error("Unexpected availability shape")
        json.decodeFromJsonElement(ListSerializer(ReservationAvailabilitySlot.serializer()), arr)
    }

    suspend fun settings(): Result<ReservationSettingsContract> = call {
        Request.Builder().url("${base() ?: error("No venue")}/settings").get().build()
    }.mapCatching { json.decodeFromString(ReservationSettingsContract.serializer(), it) }

    suspend fun productStaff(productId: String): Result<ProductStaffContract> = call {
        Request.Builder().url("${base() ?: error("No venue")}/products/$productId/staff").get().build()
    }.mapCatching { json.decodeFromString(ProductStaffContract.serializer(), it) }

    suspend fun list(filters: ReservationFilters, background: Boolean = false): Result<ReservationListResponse> = call(background) {
        val url = "${base() ?: error("No venue")}?${filters.toQueryString()}"
        Request.Builder().url(url).get().build()
    }.mapCatching { json.decodeFromString(ReservationListResponse.serializer(), it) }

    suspend fun calendar(
        dateFrom: String,
        dateTo: String,
        groupBy: String? = null,
        background: Boolean = false,
        /** D26: la marca de la carga del Calendario (reservas + clases comparten UN PIN de gerente). */
        rafaga: String? = null,
    ): Result<List<Reservation>> = call(background, cancelable = true) {
        val params = buildList {
            add("dateFrom=$dateFrom"); add("dateTo=$dateTo")
            groupBy?.let { add("groupBy=$it") }
        }.joinToString("&")
        Request.Builder().url("${base() ?: error("No venue")}/calendar?$params").get()
            .apply { if (rafaga != null) header(com.avoqado.pos.core.data.network.ForbiddenInterceptor.RAFAGA_HEADER, rafaga) }
            .build()
    }.mapCatching { body ->
        val element = json.parseToJsonElement(body)
        when (element) {
            is JsonArray -> json.decodeFromJsonElement(ListSerializer(Reservation.serializer()), element)
            is JsonObject -> {
                val arr = element["reservations"] ?: element["data"]
                    ?: error("Unexpected calendar response shape")
                json.decodeFromJsonElement(ListSerializer(Reservation.serializer()), arr)
            }
            else -> error("Unexpected calendar response shape: $body")
        }
    }

    /** [venueId]: la sucursal de un aviso de la franja (null = la de la sesión). */
    suspend fun get(id: String, venueId: String? = null, background: Boolean = false): Result<Reservation> = call(background) {
        Request.Builder().url("${base(venueId) ?: error("No venue")}/$id").get().build()
    }.mapCatching { json.decodeFromString(Reservation.serializer(), it) }

    suspend fun confirm(id: String, background: Boolean = false) = stateTransition(id, "confirm", background)
    suspend fun checkIn(id: String, background: Boolean = false) = stateTransition(id, "check-in", background)
    suspend fun complete(id: String, background: Boolean = false) = stateTransition(id, "complete", background)
    suspend fun noShow(id: String, background: Boolean = false) = stateTransition(id, "no-show", background)

    suspend fun reschedule(id: String, body: RescheduleRequest, background: Boolean = false): Result<Reservation> = call(background) {
        val payload = json.encodeToString(RescheduleRequest.serializer(), body).toRequestBody(jsonMedia)
        Request.Builder().url("${base() ?: error("No venue")}/$id/reschedule").post(payload).build()
    }.mapCatching { json.decodeFromString(Reservation.serializer(), it) }

    suspend fun cancel(id: String, body: CancelReservationRequest, background: Boolean = false): Result<Unit> = call(background) {
        val payload = json.encodeToString(CancelReservationRequest.serializer(), body).toRequestBody(jsonMedia)
        Request.Builder().url("${base() ?: error("No venue")}/$id").delete(payload).build()
    }.map { Unit }

    suspend fun create(body: CreateReservationRequest, background: Boolean = false): Result<Reservation> = call(background) {
        val payload = json.encodeToString(CreateReservationRequest.serializer(), body).toRequestBody(jsonMedia)
        Request.Builder().url(base() ?: error("No venue")).post(payload).build()
    }.mapCatching { json.decodeFromString(Reservation.serializer(), it) }

    suspend fun update(id: String, body: UpdateReservationRequest, background: Boolean = false): Result<Reservation> = call(background) {
        val payload = json.encodeToString(UpdateReservationRequest.serializer(), body).toRequestBody(jsonMedia)
        Request.Builder().url("${base() ?: error("No venue")}/$id").put(payload).build()
    }.mapCatching { json.decodeFromString(Reservation.serializer(), it) }

    // MARK: - D4 · «Sí llegó» (deshacer un «No asistió»). El `x-device-platform` lo pone el cliente compartido.

    /**
     * Lo que se revertiría, sin tocar nada. 409 `NO_SHOW_UNDO_PASS_BOOKING` / `NO_SHOW_UNDO_NOT_APPLICABLE`.
     * [venueId] en las tres de «Sí llegó»: la sucursal del aviso de la franja (null = la de la sesión).
     */
    suspend fun previewUndoNoShow(id: String, venueId: String? = null): Result<UndoNoShowPlan> = call {
        Request.Builder().url("${base(venueId) ?: error("No venue")}/$id/no-show/undo").get().build()
    }.mapCatching { body ->
        val plan = json.parseToJsonElement(body).jsonObject["plan"] ?: error("Respuesta sin plan")
        json.decodeFromJsonElement(UndoNoShowPlan.serializer(), plan)
    }

    suspend fun undoNoShow(id: String, reason: String? = null, venueId: String? = null): Result<UndoNoShowResult> = call {
        val payload = buildJsonObject { reason?.let { put("reason", JsonPrimitive(it)) } }
        Request.Builder().url("${base(venueId) ?: error("No venue")}/$id/no-show/undo")
            .post(json.encodeToString(JsonObject.serializer(), payload).toRequestBody(jsonMedia)).build()
    }.mapCatching { json.decodeFromString(UndoNoShowResult.serializer(), it) }

    /** «Marcar resuelto» del pendiente. Devuelve `resolvedAt` (idempotente: si ya estaba resuelto, el de entonces). */
    suspend fun resolveNoShowCorrection(id: String, note: String? = null, venueId: String? = null): Result<String?> = call {
        val payload = buildJsonObject { note?.let { put("note", JsonPrimitive(it)) } }
        Request.Builder().url("${base(venueId) ?: error("No venue")}/$id/no-show/undo/resolve")
            .post(json.encodeToString(JsonObject.serializer(), payload).toRequestBody(jsonMedia)).build()
    }.mapCatching { json.parseToJsonElement(it).jsonObject["resolvedAt"]?.jsonPrimitive?.contentOrNull }

    private suspend fun stateTransition(id: String, action: String, background: Boolean = false): Result<Reservation> = call(background) {
        Request.Builder().url("${base() ?: error("No venue")}/$id/$action").post(ByteArray(0).toRequestBody(jsonMedia)).build()
    }.mapCatching { json.decodeFromString(Reservation.serializer(), it) }

    /**
     * @param background la petición corre SOLA (carga inicial de una pantalla, el
     * tick de 30 s, la recarga tras un cambio ajeno, el reintento del retrier).
     * Nadie la pidió, así que su 403 no puede saltar como modal encima de lo que
     * el usuario esté haciendo — la pantalla ya tiene su error en línea y los
     * reintentos ya tienen su cuarentena.
     */
    private suspend inline fun call(
        background: Boolean = false,
        /**
         * D26: la petición se corta DE VERDAD si se cancela la corrutina (`leerCancelable`, como Informes desde D22). Sólo
         * en las lecturas del Calendario: una carga reemplazada (otra fecha, salir de la pantalla) ya no abre ni sostiene
         * el PIN de gerente. Las escrituras siguen como antes (no se corta un POST a medias).
         */
        cancelable: Boolean = false,
        crossinline buildRequest: () -> Request,
    ): Result<String> = runCatching {
        val built = buildRequest()
        val req = if (background) {
            built.newBuilder()
                .header(com.avoqado.pos.core.data.network.ForbiddenInterceptor.BACKGROUND_HEADER, "1")
                .build()
        } else {
            built
        }
        val (code, body) = if (cancelable) {
            client.leerCancelable(req)
        } else {
            withContext(Dispatchers.IO) {
                client.newCall(req).execute().use { it.code to (it.body?.string() ?: "") }
            }
        }
        if (code in 200..299) {
            body
        } else {
            Log.e(tag, "${req.method} ${req.url} -> $code: ${body.take(300)}")
            throw reservationApiException(code, body)
        }
    }
}

class ReservationApiException(
    val status: Int,
    override val message: String,
    val code: String? = null,
    val preview: String? = null,
    /**
     * hz:ea4f509b:D6 (Codex r5 #8) · ¿La contestó el SERVIDOR de Avoqado? Su error siempre trae JSON con `message`; la página HTML de
     * un intermediario (Cloudflare, un proxy) no, y un «no» suyo no dice nada de la reserva.
     */
    val propia: Boolean = true,
) : Exception(message)

/**
 * hz:ea4f509b:D6 (Codex r5 #4 y #7) · Falló ANTES de mandar: no resolvió el nombre, no conectó o no se renovó la sesión. Si OkHttp
 * ya había mandado un primer intento y lo repitió por otra ruta, ése queda en `suppressed` y ya no se sabe.
 */
internal fun nuncaSalio(error: Throwable?): Boolean = error is com.avoqado.pos.core.data.network.SesionSinRenovar ||
    // Codex r6 #9: el certificado se revisa antes de mandar (OkHttp no usa 0-RTT): tampoco salió nada.
    ((error is java.net.UnknownHostException || error is java.net.ConnectException ||
        error is javax.net.ssl.SSLHandshakeException || error is javax.net.ssl.SSLPeerUnverifiedException) && error.suppressed.isEmpty())

/**
 * Codex r6 #6 · El SERVIDOR (`validateTransition`) contesta 400 «No se puede cambiar de CONFIRMED a CONFIRMED…» cuando la reserva
 * ya está en el estado que se pidió (la confirmación guardada sin red salió justo antes del toque): ya quedó hecho.
 */
internal fun yaEstabaEnEseEstado(error: Throwable?): Boolean =
    error is ReservationApiException && error.propia && error.status == 400 &&
        MISMO_ESTADO.containsMatchIn(error.message.orEmpty())

private val MISMO_ESTADO = Regex("""No se puede cambiar de (\w+) a \1\b""")

/** Un 502 o 504 lo contesta el intermediario que se cansó de esperar: el SERVIDOR pudo haberlo guardado. */
internal fun contestoElIntermediario(error: Throwable?): Boolean =
    error is ReservationApiException && (error.status == 502 || error.status == 504)

internal fun reservationApiException(status: Int, body: String): ReservationApiException {
    val payload = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
    val details = payload?.get("details") as? JsonObject
    val previewElement = details?.get("preview")
    val preview = when (previewElement) {
        is kotlinx.serialization.json.JsonPrimitive -> previewElement.contentOrNull
        is JsonObject -> {
            val occupancy = previewElement["occupancy"]?.jsonPrimitive?.intOrNull
            val limit = previewElement["limit"]?.jsonPrimitive?.intOrNull
            if (occupancy != null && limit != null) "$occupancy de $limit" else null
        }
        else -> null
    }
    return ReservationApiException(
        status = status,
        message = apiErrorMessage(status, body),
        code = payload?.get("code")?.jsonPrimitive?.contentOrNull,
        preview = preview,
        propia = com.avoqado.pos.core.data.network.RespuestaProhibida.esDenegacionPropia(body),
    )
}
