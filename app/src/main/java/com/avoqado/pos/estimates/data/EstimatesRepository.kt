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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "📋 EstimatesRepo"
private val JSON_MEDIA = "application/json".toMediaType()

/** El tope que acepta el SERVIDOR. */
private const val POR_PAGINA = 50

/** Se mandó y no sabemos si quedó. */
data object PresupuestoSinConfirmar : Exception(
    "No sabemos si el presupuesto se creó. Búscalo en la lista antes de crearlo otra vez.",
)

/** Una lista que llega por páginas (hz:0ee8cafa:D4): la completa ([texto] vacío) o la de «Buscar». */
data class ListaPorPaginas(
    val texto: String = "",
    val estimates: List<Estimate> = emptyList(),
    /** Cuántos hay en el SERVIDOR, no en el aparato. */
    val total: Int? = null,
    /** La última que llegó; 0 = todavía ninguna. */
    val pagina: Int = 0,
    val hayMas: Boolean = false,
    val cargandoMas: Boolean = false,
    val falloAlCargarMas: Boolean = false,
    /** Sólo en «Buscar»: por qué no se pudo preguntar. El de la lista completa es `falloDeCarga`. */
    val fallo: FalloDeLectura? = null,
    /** Cuál lectura desde el principio es: dos seguidas pueden traer lo mismo, y la página de una no va detrás de la otra. */
    val lectura: Int = 0,
) {
    /** La página [numero], detrás de lo que ya había. Uno nuevo recorre las páginas y repite el último: se queda una vez. */
    fun con(numero: Int, r: EstimatesListResponse) = ListaPorPaginas(
        texto = texto,
        estimates = (estimates + r.resolved).distinctBy { it.id },
        total = r.pagination?.total,
        pagina = numero,
        hayMas = r.resolved.isNotEmpty() && numero < (r.pagination?.totalPages ?: 1),
        lectura = lectura,
    )
}

@Singleton
class EstimatesRepository @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val envio = EnvioConLlave(client)

    // MARK: - State Flows

    private val _lista = MutableStateFlow(ListaPorPaginas())
    val lista: StateFlow<ListaPorPaginas> = _lista.asStateFlow()

    private val _busqueda = MutableStateFlow(ListaPorPaginas())
    val busqueda: StateFlow<ListaPorPaginas> = _busqueda.asStateFlow()

    private val lecturas = AtomicInteger()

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
            _lista.value = ListaPorPaginas()
            _busqueda.value = ListaPorPaginas()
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

    /** Una página; [texto] vacío = todos. Truena si no llegó o no se puede leer: `FalloDeLectura.de` dice cuál de las dos. */
    private suspend fun leer(texto: String, pagina: Int): EstimatesListResponse {
        val url = checkNotNull(baseUrl()).toHttpUrl().newBuilder()
            .addQueryParameter("page", "$pagina")
            .addQueryParameter("pageSize", "$POR_PAGINA")
            .apply { if (texto.isNotEmpty()) addQueryParameter("search", texto) }
            .build()
        val (code, body) = executeRequest(Request.Builder().url(url).get().build())
        check(code in 200..299 && body.isNotEmpty()) { "HTTP $code" }
        return json.decodeFromString<EstimatesListResponse>(body)
    }

    /** La primera página de todos. */
    suspend fun fetchEstimates() {
        val sello = vaciarSiCambioLaSesion()
        if (secureStorage.venueId == null) { _isLoading.value = false; return }
        _isLoading.value = true

        try {
            val leida = ListaPorPaginas(lectura = lecturas.incrementAndGet()).con(1, leer("", 1))
            siSigue(sello) {
                _lista.value = leida
                _falloDeCarga.value = null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "❌ fetchEstimates: ${e.message}", e)
            siSigue(sello) { _falloDeCarga.value = FalloDeLectura.de(e) }
        } finally {
            siSigue(sello) { _isLoading.value = false }
        }
    }

    /** Pregunta por [texto] en TODOS los del negocio. Una respuesta que llega cuando ya se busca otra cosa no se publica. */
    suspend fun buscar(texto: String) {
        val sello = vaciarSiCambioLaSesion()
        siSigue(sello) {
            // Lo que ya se había hallado se queda a la vista, pero vuelve a «Buscando…»: todavía no se sabe si está.
            _busqueda.update { ListaPorPaginas(texto, if (it.texto == texto) it.estimates else emptyList()) }
        }
        if (texto.isEmpty()) return
        fun publicar(cambio: (ListaPorPaginas) -> ListaPorPaginas) =
            siSigue(sello) { _busqueda.update { if (it.texto == texto) cambio(it) else it } }
        try {
            val leida = ListaPorPaginas(texto, lectura = lecturas.incrementAndGet()).con(1, leer(texto, 1))
            publicar { leida }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "❌ buscar: ${e.message}", e)
            publicar { it.copy(fallo = FalloDeLectura.de(e)) }
        }
    }

    /** La página que sigue: de todos ([texto] vacío) o de lo que se busca. */
    suspend fun cargarMas(texto: String) {
        val sello = secureStorage.generacion
        val lista = if (texto.isEmpty()) _lista else _busqueda
        val antes = lista.value
        if (antes.texto != texto || !antes.hayMas || antes.cargandoMas) return
        val pidiendo = antes.copy(cargandoMas = true, falloAlCargarMas = false)
        if (!lista.compareAndSet(antes, pidiendo)) return
        // compareAndSet: si mientras tanto se volvió a leer desde el principio, esta página ya no va detrás de nada.
        try {
            val leida = pidiendo.con(antes.pagina + 1, leer(texto, antes.pagina + 1))
            siSigue(sello) { lista.compareAndSet(pidiendo, leida) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "❌ cargarMas: ${e.message}", e)
            siSigue(sello) { lista.compareAndSet(pidiendo, antes.copy(falloAlCargarMas = true)) }
        } finally {
            lista.compareAndSet(pidiendo, antes) // salió de la pantalla a media carga: que no se quede «cargando»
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
