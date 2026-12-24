package com.avoqado.pos.estimates.data

import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.EnvioConLlave
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.data.network.conSello
import com.avoqado.pos.estimates.data.model.Estimate
import com.avoqado.pos.estimates.data.model.EstimatesListResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
    private val envio = EnvioConLlave(client)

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

    // MARK: - Presupuestos de quien salió (hz:40b5938b:D2)

    private var generacionDeLaLista: Long? = null

    /**
     * Este repositorio vive lo que vive la app: sin esto, quien entraba (o la otra sucursal) veía los presupuestos, con los nombres
     * de los clientes, de quien salió. Mismo patrón que `ArticlesRepository.vaciarSiCambioLaSesion`. Devuelve el sello de esta sesión.
     */
    @Synchronized
    fun vaciarSiCambioLaSesion(): Long {
        val actual = secureStorage.generacion
        if (generacionDeLaLista != null && generacionDeLaLista != actual) {
            _estimates.value = emptyList()
            _falloDeCarga.value = null
            _errorMessage.value = null
            _isLoading.value = true
        }
        generacionDeLaLista = actual
        return actual
    }

    /** Publica sólo si sigue adentro quien pidió la lista. */
    @Synchronized
    private fun siSigue(sello: Long, publicar: () -> Unit) {
        if (secureStorage.generacion == sello) publicar()
    }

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
        val sello = vaciarSiCambioLaSesion()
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
                siSigue(sello) {
                    _estimates.value = list
                    _falloDeCarga.value = null
                }
                Log.d(TAG, "✅ Loaded ${list.size} estimates")
            } else {
                Log.e(TAG, "❌ fetchEstimates error: HTTP $code")
                siSigue(sello) { _falloDeCarga.value = FalloDeLectura.SERVIDOR }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "❌ fetchEstimates exception: ${e.message}", e)
            siSigue(sello) { _falloDeCarga.value = FalloDeLectura.de(e) }
        } finally {
            siSigue(sello) { _isLoading.value = false }
        }
    }

    // MARK: - Create

    /** Si falla, el `message` ya es lo que se le dice a la persona; [PresupuestoSinConfirmar] = se mandó y no se supo. */
    suspend fun createEstimate(payload: String): Result<Unit> {
        val respaldo = "No se pudo crear el presupuesto. Inténtalo de nuevo."
        val sello = secureStorage.generacion
        val url = baseUrl() ?: return Result.failure(IllegalStateException(respaldo))
        return try {
            // hz:40b5938b:D4: con llave; OkHttp reenvía solo un POST cuya respuesta se perdió, y sin ella un toque dejaba dos iguales.
            val desenlace = envio.post(url, payload, confirma = ::presupuestoCreado) { conSello(sello) }
            when (desenlace) {
                EnvioConLlave.Desenlace.SinConfirmar -> Result.failure(PresupuestoSinConfirmar)
                is EnvioConLlave.Desenlace.NuncaSalio ->
                    Result.failure(
                        IllegalStateException(
                            if (FalloDeLectura.de(desenlace.porque) == FalloDeLectura.SERVIDOR) respaldo
                            else ServerErrorText.humanize(java.net.UnknownHostException()),
                        ),
                    )
                is EnvioConLlave.Desenlace.Respondio ->
                    if (desenlace.codigo in 200..299) {
                        Log.d(TAG, "✅ Estimate created")
                        Result.success(Unit)
                    } else {
                        Log.e(TAG, "❌ createEstimate error: HTTP ${desenlace.codigo}")
                        Result.failure(IllegalStateException(ServerErrorText.fromResponseBody(desenlace.cuerpo, respaldo)))
                    }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // `SesionCambiada`: el primer envío pudo llegar antes de que entrara otra persona.
            Log.e(TAG, "❌ createEstimate exception: ${e.message}", e)
            Result.failure(PresupuestoSinConfirmar)
        }
    }

    private fun presupuestoCreado(cuerpo: String): Boolean =
        runCatching { (json.parseToJsonElement(cuerpo) as JsonObject)["data"] is JsonObject }.getOrDefault(false)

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
