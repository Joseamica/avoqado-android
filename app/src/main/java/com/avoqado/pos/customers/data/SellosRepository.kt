package com.avoqado.pos.customers.data

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.AutorizacionDeApertura
import com.avoqado.pos.core.data.network.EnvioConLlave
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.RespuestaProhibida
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.data.network.SesionCambiada
import com.avoqado.pos.core.data.network.conSello
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** Tarjeta de sellos VIGENTE de un cliente. `stampsRequired` es el de la TARJETA, no el de la configuración. */
@Serializable
data class TarjetaDeSellos(
    val stampsEarned: Int,
    val stampsRequired: Int,
    val rewardLabel: String,
    val pendingRewards: Int,
    val stampCardId: String? = null,
    val version: Int = 0,
    val stampsEnabled: Boolean = false,
)

sealed interface ResultadoDeAjuste {
    data class Hecho(val to: Int, val completed: Boolean) : ResultadoDeAjuste
    data class Cambio(val stampsEarned: Int) : ResultadoDeAjuste
    data object Apagado : ResultadoDeAjuste
    data object SinRed : ResultadoDeAjuste

    /** hz:95925cb6:D3: se mandó y no sabemos si quedó. El diálogo sigue abierto, en gris; repetirlo contesta lo que ya se hizo. */
    data object SinConfirmar : ResultadoDeAjuste
    data class Error(val mensaje: String) : ResultadoDeAjuste

    /** hz:a3cf9914:D28: con candado, el teclado se canceló o el PIN renovado tampoco sirvió. El diálogo sigue abierto, en gris. */
    data object SinAutorizar : ResultadoDeAjuste

    /** hz:a3cf9914:D28: el 403 renovable de `loyalty:adjust`. Sólo va del repositorio al ViewModel; la pantalla nunca lo ve. */
    data object PinOtraVez : ResultadoDeAjuste
}

/**
 * Sellos a mano. ONLINE-ONLY a propósito: necesita el CAS del servidor, así que nada se encola.
 */
@Singleton
class SellosRepository @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val envio = EnvioConLlave(client)

    /** Seam de pruebas: apuntar a un MockWebServer. */
    internal var baseUrl: String = ApiConstants.BASE_URL

    private fun url(customerId: String, tail: String): String? {
        val venueId = secureStorage.venueId ?: return null
        return "$baseUrl/mobile/venues/$venueId/customers/$customerId/$tail"
    }

    private suspend fun ejecutar(request: Request): Pair<Int, String> = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use { it.code to (it.body?.string() ?: "") }
    }

    /**
     * null = no se pinta la sección (sin plan, o programa de sellos apagado). Falla con [IOException] si no hay red.
     * @param aunqueApagado hz:797e1cc9:D2: el carrito de «Cobrar» también quiere los premios ya ganados de un programa que se apagó: se
     *   siguen pudiendo usar (el escaneo los ofrece igual).
     */
    suspend fun obtener(customerId: String, aunqueApagado: Boolean = false): Result<TarjetaDeSellos?> {
        val u = url(customerId, "stamp-card") ?: return Result.failure(IllegalStateException("Sin sucursal activa"))
        return try {
            // Consulta que corre sola al abrir la ficha: su 403 de plan no debe sacar el modal de permisos.
            val req = Request.Builder().url(u).header(ForbiddenInterceptor.BACKGROUND_HEADER, "1").get().build()
            val (code, body) = ejecutar(req)
            when {
                code == 403 -> Result.success(null)
                code in 200..299 -> {
                    val t = json.decodeFromString(TarjetaDeSellos.serializer(), body)
                    Result.success(if (t.stampsEnabled || (aunqueApagado && t.pendingRewards > 0)) t else null)
                }
                else -> Result.failure(IllegalStateException("HTTP $code"))
            }
        } catch (e: IOException) {
            Result.failure(e)
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * @param autorizacion hz:a3cf9914:D28: la de una apertura con candado. Con ella la petición sale con el sello de la apertura,
     *   su token y `LOCAL_ERROR` (el interceptor no abre su teclado) y el 403 se clasifica aquí. Sin ella, como siempre.
     */
    suspend fun ajustar(
        customerId: String,
        total: Int,
        motivo: String,
        vista: TarjetaDeSellos,
        autorizacion: AutorizacionDeApertura? = null,
    ): ResultadoDeAjuste {
        val u = url(customerId, "stamps/adjust") ?: return ResultadoDeAjuste.Error("Sin negocio activo")
        return try {
            val payload = buildJsonObject {
                put("stampsEarned", total)
                put("expectedStampCardId", vista.stampCardId)
                put("expectedStampsEarned", vista.stampsEarned)
                put("expectedVersion", vista.version)
                // F1: la meta que vio el usuario; el servidor da 409 si cambió (sin cartilla, la de la configuración).
                put("expectedStampsRequired", vista.stampsRequired)
                put("reason", motivo.trim())
            }.toString()
            val desenlace = envio.post(u, payload, confirma = { totalAjustado(it) != null }) {
                // hz:95925cb6:D3: la repetición también sale sólo con la sesión de quien tocó «Guardar».
                conSello(autorizacion?.sello ?: secureStorage.generacion)
                if (autorizacion != null) header(ForbiddenInterceptor.LOCAL_ERROR_HEADER, "1")
                autorizacion?.token?.let { header(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER, it) }
            }
            val (code, body) = when (desenlace) {
                is EnvioConLlave.Desenlace.NuncaSalio -> return ResultadoDeAjuste.SinRed
                EnvioConLlave.Desenlace.SinConfirmar -> return ResultadoDeAjuste.SinConfirmar
                is EnvioConLlave.Desenlace.Respondio -> desenlace
            }
            val obj = objeto(body)
            if (code in 200..299) {
                ResultadoDeAjuste.Hecho(
                    to = totalAjustado(body) ?: return ResultadoDeAjuste.SinConfirmar,
                    completed = obj?.get("completed")?.jsonPrimitive?.contentOrNull == "true",
                )
            } else if (code == 403 && autorizacion != null) {
                // Con candado el 403 no pasa por el teclado del interceptor: el renovable de ESTE permiso pide el PIN otra vez;
                // cualquier otro (plan, que la ruta revisa antes del permiso; acceso; otro permiso) es el rojo del diálogo.
                if (RespuestaProhibida.esRenovable(body, PERMISO)) {
                    ResultadoDeAjuste.PinOtraVez
                } else {
                    ResultadoDeAjuste.Error(ServerErrorText.fromResponseBody(body, "No se pudieron ajustar los sellos"))
                }
            } else {
                errorDe(code, obj)
            }
        } catch (e: SesionCambiada) {
            ResultadoDeAjuste.SinAutorizar // con candado ya entró otra persona: no es falta de red
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            ResultadoDeAjuste.Error("No se pudieron ajustar los sellos")
        }
    }

    companion object {
        /** El permiso de ajustar sellos a mano (`mobile.routes.ts`, `checkPermission('loyalty:adjust')`). */
        const val PERMISO = "loyalty:adjust"
    }

    private fun objeto(body: String): JsonObject? = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()

    /** El total que quedó, según el SERVIDOR; null = eso no lo contestó la ruta de ajustar. */
    private fun totalAjustado(body: String): Int? = runCatching { objeto(body)?.get("to")?.jsonPrimitive?.intOrNull }.getOrNull()

    private fun errorDe(code: Int, obj: JsonObject?): ResultadoDeAjuste {
        val c = obj?.get("code")?.jsonPrimitive?.contentOrNull
        return when {
            code == 409 && c == "STAMPS_CHANGED" -> {
                val n = (obj["details"] as? JsonObject)?.get("stampsEarned")?.jsonPrimitive?.intOrNull
                if (n != null) ResultadoDeAjuste.Cambio(n) else ResultadoDeAjuste.Error("Los sellos cambiaron. Revisa y vuelve a intentar")
            }
            code == 409 && c == "STAMPS_DISABLED" -> ResultadoDeAjuste.Apagado
            c == "NO_CHANGE" -> ResultadoDeAjuste.Error("Ese ya es el número de sellos")
            c == "ABOVE_GOAL" -> ResultadoDeAjuste.Error("No puede pasar de la meta de la tarjeta")
            c == "INVALID_REASON" -> ResultadoDeAjuste.Error("El motivo debe tener entre 5 y 500 caracteres")
            else -> ResultadoDeAjuste.Error("No se pudieron ajustar los sellos")
        }
    }
}
