package com.avoqado.pos.customerdisplay

import android.util.Log
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Authenticator
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** La calificación del cliente sobre UN ticket ya pagado. */
data class Calificacion(
    /** La llave del ticket. */
    val ticket: String,
    /** El SERVIDOR confirmó que este ticket se puede calificar. */
    val sePregunta: Boolean = false,
    /** La que escribió el dueño (Pro); null = la de fábrica. */
    val pregunta: String? = null,
    val motivos: List<String> = emptyList(),
    val ligaDeGoogle: String? = null,
    val estrellas: Int = 0,
    /** Ya salió: no se cambia. */
    val enviada: Boolean = false,
) {
    val pideMotivo get() = estrellas in 1..3 && !enviada
    val aGoogle get() = ligaDeGoogle?.takeIf { estrellas == 5 }
}

/**
 * Dueño único de la calificación ya pagado (founder, 25-dic-2026: docs/audit/2026-12-25-preguntas-de-calificacion), gemelo del de la TPV.
 * Vive en la app, no en la pantalla ni en el cobro: en Mesas, «Listo» destruye el cobro con el cliente todavía tocando. Un ticket, un
 * envío. Si no hay red, la calificación se pierde (el cliente la puede dar desde su ticket): nunca frena, repite ni toca un cobro.
 */
@Singleton
class CalificacionYaPagada internal constructor(
    private val alcance: CoroutineScope,
    private val pedir: suspend (ruta: String, cuerpo: String?) -> Pair<Int, String>,
) {
    @Inject constructor(client: OkHttpClient) :
        this(CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), peticionesDelTicket(client, ApiConstants.BASE_URL))

    private val _estado = MutableStateFlow<Calificacion?>(null)
    val estado: StateFlow<Calificacion?> = _estado.asStateFlow()
    private var sinMotivo: Job? = null

    /** El cliente ve el «Gracias» de este ticket. Lo que el anterior dejó sin motivo sale ahora. */
    fun preguntar(ticket: String) {
        if (_estado.value?.ticket == ticket) return
        motivo(null)
        _estado.value = Calificacion(ticket)
        alcance.launch {
            val datos = intentar(2, "$ticket/review/status")?.let(::leer)?.takeIf { it.texto("canSubmit") == "true" } ?: return@launch
            _estado.update { actual ->
                if (actual?.ticket != ticket) actual
                else actual.copy(
                    sePregunta = true,
                    pregunta = datos.texto("question"),
                    motivos = runCatching { datos["reasons"]!!.jsonArray.map { it.jsonPrimitive.content } }.getOrNull()
                        ?.takeIf { it.isNotEmpty() } ?: MOTIVOS_DE_FABRICA,
                    ligaDeGoogle = datos.texto("googleReviewUrl"),
                )
            }
        }
    }

    /** Con 4 y 5 sale en el acto; con 1 a 3 espera el motivo, a lo más [ESPERA_DEL_MOTIVO_MS]. Mientras no sale, se puede corregir. */
    fun calificar(estrellas: Int) {
        val actual = _estado.value?.takeIf { it.sePregunta && !it.enviada } ?: return
        sinMotivo?.cancel()
        _estado.value = actual.copy(estrellas = estrellas)
        if (estrellas > 3) mandarCalificacion(null) else sinMotivo = alcance.launch { delay(ESPERA_DEL_MOTIVO_MS); mandarCalificacion(null) }
    }

    fun motivo(motivo: String?) {
        if (_estado.value?.pideMotivo != true) return
        sinMotivo?.cancel()
        mandarCalificacion(motivo)
    }

    private fun mandarCalificacion(motivo: String?) {
        val c = _estado.value ?: return
        _estado.value = c.copy(enviada = true)
        val nota = buildJsonObject {
            put("overallRating", c.estrellas)
            motivo?.let { put("comment", it) }
            put("fromDevice", true)
        }
        alcance.launch { intentar(3, "${c.ticket}/review", nota.toString()) }
    }

    /** La red y el 5xx se reintentan; cualquier otra respuesta es final (400 = ese ticket ya estaba calificado). */
    private suspend fun intentar(veces: Int, ruta: String, cuerpo: String? = null): Pair<Int, String>? {
        repeat(veces) { i ->
            if (i > 0) delay(2_000L * i)
            try {
                pedir(ruta, cuerpo).let { if (it.first < 500) return it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("⭐", "Calificación, intento ${i + 1} de $veces: ${e.javaClass.simpleName}")
            }
        }
        return null
    }

    private fun leer(respuesta: Pair<Int, String>): JsonObject? =
        runCatching { Json.parseToJsonElement(respuesta.second).jsonObject["data"]?.jsonObject }.getOrNull()

    private fun JsonObject.texto(campo: String): String? =
        runCatching { this[campo]?.jsonPrimitive?.contentOrNull }.getOrNull()?.takeIf { it.isNotBlank() }

    private companion object {
        const val ESPERA_DEL_MOTIVO_MS = 20_000L
        val MOTIVOS_DE_FABRICA = listOf("Tiempo de espera", "Atención", "Otro")
    }
}

/**
 * GET (sin cuerpo) o POST a la reseña pública del ticket. Una calificación que falla nunca pone a la caja «Sin conexión», ni renueva la
 * sesión, ni saca un aviso (Codex plan r1 #1).
 */
internal fun peticionesDelTicket(client: OkHttpClient, base: String): suspend (String, String?) -> Pair<Int, String> {
    val propio = client.newBuilder().authenticator(Authenticator.NONE).callTimeout(8, TimeUnit.SECONDS)
        .apply { interceptors().removeAll { it is com.avoqado.pos.core.data.network.ConnectivityInterceptor } }
        .build()
    return { ruta, cuerpo ->
        val peticion = Request.Builder().url("$base/public/receipt/$ruta").header(ForbiddenInterceptor.BACKGROUND_HEADER, "1")
            .apply { if (cuerpo != null) post(cuerpo.toRequestBody("application/json".toMediaType())) }
            .build()
        withContext(Dispatchers.IO) { propio.newCall(peticion).execute().use { it.code to it.body?.string().orEmpty() } }
    }
}
