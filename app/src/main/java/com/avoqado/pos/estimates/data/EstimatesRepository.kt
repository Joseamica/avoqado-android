package com.avoqado.pos.estimates.data

import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.core.data.network.nuncaSalio
import com.avoqado.pos.estimates.data.model.Estimate
import com.avoqado.pos.estimates.data.model.EstimatesListResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "📋 EstimatesRepo"
private val JSON_MEDIA = "application/json".toMediaType()

/** Se mandó y no sabemos si quedó. */
data object PresupuestoSinConfirmar : Exception(
    "No sabemos si el presupuesto se creó. Búscalo en la lista antes de crearlo otra vez.",
)

@Singleton
class EstimatesRepository @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true }

    // MARK: - State Flows

    private val _estimates = MutableStateFlow<List<Estimate>>(emptyList())
    val estimates: StateFlow<List<Estimate>> = _estimates.asStateFlow()

    /** Nace en `true`: hasta la primera respuesta no se sabe si hay presupuestos. */
    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    /** hz:00e03653:D16: por qué falló la última lectura. Sin él, una lista vacía sin internet decía «No hay presupuestos». */
    private val _falloDeCarga = MutableStateFlow<FalloDeLectura?>(null)
    val falloDeCarga: StateFlow<FalloDeLectura?> = _falloDeCarga.asStateFlow()

    // MARK: - Helpers

    private fun baseUrl(): String? {
        val venueId = secureStorage.venueId ?: return null
        return "${ApiConstants.BASE_URL}/mobile/venues/$venueId/estimates"
    }

    private suspend fun executeRequest(request: Request): Pair<Int, String> =
        withContext(Dispatchers.IO) {
            val response = client.newCall(request).execute()
            response.code to (response.body?.string() ?: "")
        }

    // MARK: - Fetch

    suspend fun fetchEstimates() {
        val url = baseUrl() ?: run { _isLoading.value = false; return }
        _isLoading.value = true

        try {
            val request = Request.Builder()
                .url(url)
                .get()
                .build()

            val (code, body) = executeRequest(request)
            if (code in 200..299 && body.isNotEmpty()) {
                val wrapper = json.decodeFromString<EstimatesListResponse>(body)
                val list = wrapper.resolved
                _estimates.value = list
                _falloDeCarga.value = null
                Log.d(TAG, "✅ Loaded ${list.size} estimates")
            } else {
                Log.e(TAG, "❌ fetchEstimates error: HTTP $code")
                _falloDeCarga.value = FalloDeLectura.SERVIDOR
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "❌ fetchEstimates exception: ${e.message}", e)
            _falloDeCarga.value = FalloDeLectura.de(e)
        } finally {
            _isLoading.value = false
        }
    }

    // MARK: - Create

    /** Si falla, el `message` ya es lo que se le dice a la persona; [PresupuestoSinConfirmar] = se mandó y no se supo. */
    suspend fun createEstimate(payload: String): Result<Unit> {
        val respaldo = "No se pudo crear el presupuesto. Inténtalo de nuevo."
        val url = baseUrl() ?: return Result.failure(IllegalStateException(respaldo))
        return try {
            val body = payload.toRequestBody(JSON_MEDIA)
            val request = Request.Builder()
                .url(url)
                .post(body)
                .build()

            val (code, respuesta) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Estimate created")
                Result.success(Unit)
            } else {
                Log.e(TAG, "❌ createEstimate error: HTTP $code")
                // Un 5xx o un 408 pueden llegar después de que sí se creó (mismo criterio que `EnvioConLlave`).
                val enDuda = code == 408 || code >= 500
                Result.failure(if (enDuda) PresupuestoSinConfirmar else IllegalStateException(ServerErrorText.fromResponseBody(respuesta, respaldo)))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "❌ createEstimate exception: ${e.message}", e)
            // ponytail: esta ruta no tiene llave contra repetidos; si se mandó y no se supo, la lista dice la verdad.
            Result.failure(
                when {
                    e is SesionSinRenovar && FalloDeLectura.de(e) == FalloDeLectura.SERVIDOR -> IllegalStateException(respaldo, e)
                    e is SesionSinRenovar || nuncaSalio(e) -> IllegalStateException(ServerErrorText.humanize(java.net.UnknownHostException()), e)
                    else -> PresupuestoSinConfirmar
                },
            )
        }
    }

    // MARK: - Update

    suspend fun updateEstimate(estimateId: String, payload: String): Boolean {
        val url = baseUrl() ?: return false
        return try {
            val body = payload.toRequestBody(JSON_MEDIA)
            val request = Request.Builder()
                .url("$url/$estimateId")
                .patch(body)
                .build()

            val (code, _) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Estimate $estimateId updated")
                fetchEstimates()
                true
            } else {
                Log.e(TAG, "❌ updateEstimate error: HTTP $code")
                _errorMessage.value = "Error al actualizar presupuesto"
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ updateEstimate exception: ${e.message}", e)
            _errorMessage.value = "Error al actualizar presupuesto"
            false
        }
    }

    // MARK: - Delete

    suspend fun deleteEstimate(estimateId: String): Boolean {
        val url = baseUrl() ?: return false
        return try {
            val request = Request.Builder()
                .url("$url/$estimateId")
                .delete()
                .build()

            val (code, _) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Estimate $estimateId deleted")
                fetchEstimates()
                true
            } else {
                Log.e(TAG, "❌ deleteEstimate error: HTTP $code")
                _errorMessage.value = "Error al eliminar presupuesto"
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ deleteEstimate exception: ${e.message}", e)
            _errorMessage.value = "Error al eliminar presupuesto"
            false
        }
    }
}
