package com.avoqado.pos.reservations.data

import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ConnectivityInterceptor
import com.avoqado.pos.reservations.data.model.AddToWaitlistRequest
import com.avoqado.pos.reservations.data.model.PromoteWaitlistRequest
import com.avoqado.pos.reservations.data.model.WaitlistEntry
import com.avoqado.pos.reservations.data.model.WaitlistStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

@Singleton
class WaitlistApi @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
    @Named("apiBaseUrl") private val baseUrlProvider: () -> String,
) {
    private val tag = "📝Waitlist"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; isLenient = true }
    private val jsonMedia = "application/json".toMediaType()

    /**
     * hz:446f6f48:D5: el de [add]. OkHttp repite solo un POST cuya conexión se corta a medio envío, y el alta no lleva una llave que el
     * SERVIDOR reconozca: quedaban dos filas con un solo toque. Sin ese reenvío, el corte sale como «No se pudo confirmar». La conexión
     * es nueva porque, sin él, una guardada que el SERVIDOR ya cerró fallaría (igual que «Pagar después» en `OrderRepository`).
     * La hoja no se puede cerrar mientras manda: con el SERVIDOR mudo se rinde a los ≈15 s y no pone la caja en «Sin conexión»,
     * como `ReservationApi`.
     */
    private val sinReenvio = client.newBuilder()
        .apply { interceptors().removeAll { it is ConnectivityInterceptor } }
        .retryOnConnectionFailure(false)
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private fun base(): String? {
        val v = secureStorage.venueId ?: return null
        return "${baseUrlProvider()}/dashboard/venues/$v/reservations/waitlist"
    }

    suspend fun list(status: WaitlistStatus? = null): Result<List<WaitlistEntry>> = call {
        val url = base() ?: error("No venue")
        val full = if (status != null) "$url?status=${status.name}" else url
        Request.Builder().url(full).get().build()
    }.mapCatching { body ->
        val element = json.parseToJsonElement(body)
        when (element) {
            is JsonArray -> json.decodeFromJsonElement(ListSerializer(WaitlistEntry.serializer()), element)
            is JsonObject -> {
                val arr = element["data"] ?: error("Unexpected waitlist response shape")
                json.decodeFromJsonElement(ListSerializer(WaitlistEntry.serializer()), arr)
            }
            else -> error("Unexpected waitlist response: $body")
        }
    }

    suspend fun add(body: AddToWaitlistRequest): Result<WaitlistEntry> = call(sinReenvio) {
        val payload = json.encodeToString(AddToWaitlistRequest.serializer(), body).toRequestBody(jsonMedia)
        Request.Builder().url(base() ?: error("No venue")).post(payload).build()
    }.mapCatching { json.decodeFromString(WaitlistEntry.serializer(), it) }

    suspend fun remove(entryId: String): Result<Unit> = call {
        Request.Builder().url("${base() ?: error("No venue")}/$entryId").delete().build()
    }.map { Unit }

    suspend fun promote(entryId: String, body: PromoteWaitlistRequest): Result<WaitlistEntry> = call {
        val payload = json.encodeToString(PromoteWaitlistRequest.serializer(), body).toRequestBody(jsonMedia)
        Request.Builder().url("${base() ?: error("No venue")}/$entryId/promote").post(payload).build()
    }.mapCatching { json.decodeFromString(WaitlistEntry.serializer(), it) }

    private suspend inline fun call(cliente: OkHttpClient = client, crossinline buildRequest: () -> Request): Result<String> = runCatching {
        val req = buildRequest()
        val (code, body) = withContext(Dispatchers.IO) {
            cliente.newCall(req).execute().use { it.code to (it.body?.string() ?: "") }
        }
        if (code in 200..299) {
            body
        } else {
            Log.e(tag, "${req.method} ${req.url} -> $code: ${body.take(300)}")
            error(apiErrorMessage(code, body))
        }
    }
}
