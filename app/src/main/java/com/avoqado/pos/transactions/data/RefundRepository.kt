package com.avoqado.pos.transactions.data

// ============================================================================
// TODO [HIGH RISK - DISABLED IN UI]
// ============================================================================
// The unassociated refund flow is currently HIDDEN in the UI because creating
// a refund corrupts backend financial reports. The repository code is kept so
// re-enabling is trivial once the server is fixed.
//
// Server bugs (avoqado-server):
//   1. sales-summary.dashboard.service.ts:150-160 — sums REFUNDED Payment
//      amounts without Math.abs(), inflating gross sales.
//   2. cashCloseout.dashboard.service.ts:66-74 — only counts COMPLETED
//      payments; refunds are skipped, breaking expected-cash math.
//   3. moneygiver-settlement.job.ts:265 — only counts COMPLETED; card
//      refunds are missing from settlement.
//   4. availableBalance.dashboard.service.ts:102-113, 248-261 — only
//      counts COMPLETED cash; available balance is overstated.
//   5. refund.mobile.service.ts:97-117 — creates BOTH a negative Payment AND
//      a CashDrawerEvent PAY_OUT. Today these don't double-count because most
//      queries filter REFUNDED out, but fixing #1-#4 will start double-
//      counting unless one source of truth is chosen.
//
// Also: this repository sends `items` in the request body but the server
// controller never reads them, so inventory is NEVER restored on a refund.
//
// See full audit in TransactionsScreen.kt next to the disabled refund button.
// ============================================================================

import com.avoqado.pos.transactions.data.model.StoreCreditAbono
import com.avoqado.pos.transactions.data.model.StoreCreditAbonoTolerante
import com.avoqado.pos.transactions.data.model.DEVOLVER_CON_SALDO
import com.avoqado.pos.transactions.data.model.PedidoDeReparto
import com.avoqado.pos.transactions.data.model.RefundPart
import com.avoqado.pos.transactions.data.model.RefundPreview
import com.avoqado.pos.transactions.data.model.Reparto
import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.SelloDePeticion
import com.avoqado.pos.core.data.network.SesionCambiada
import com.avoqado.pos.core.data.network.SesionSinRenovar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "💸 RefundRepo"

class RefundApiException(
    val statusCode: Int,
    override val message: String,
    /** El `code` del rechazo (p. ej. `STORE_CREDIT_…`): decide si lo pendiente se borra (`esRechazoDefinitivoDeSaldo`). */
    val code: String? = null,
    /**
     * ¿Lo dijo NUESTRO servidor? Sólo si la respuesta devolvió el `X-Correlation-ID` de SU petición (`conPruebaDeOrigen`). Sin esa
     * prueba (`false`, el default) lo pendiente del saldo a favor se conserva (Codex apps r2-r3, P1).
     */
    val delServidor: Boolean = false,
    /** Antes de éste hubo otro envío del MISMO reembolso que se quedó sin respuesta ([EnviosSinRespuesta]). */
    val trasOtroSinRespuesta: Boolean = false,
) : Exception(message) {
    /**
     * ¿Este «no» prueba que con esa llave no quedó nada escrito, ni de este envío ni de uno anterior? Un 403 no lo prueba: el SERVIDOR
     * pide el PIN ANTES de reconocer la llave, así que el reembolso pudo quedar hecho y perderse la respuesta (hz:801a9cf9:D2). Tampoco
     * los que salen del candado de la venta, también antes de la llave (`rechazoDeSaldo.ts` del SERVIDOR).
     */
    val esDefinitivo: Boolean get() = delServidor && statusCode in 400..499 && statusCode !in setOf(401, 403, 408, 429) &&
        code !in setOf("IDEMPOTENCY_KEY_REUSED", "REFUND_AUTHORITY_UNAVAILABLE", "REFUND_AUTHORITY_CHANGED", "ORDER_LOCK_SCOPE_TOO_LARGE")
    /** «No tienes permiso» o «tu sesión venció», y de verdad fue lo único que salió: si es el PRIMER envío, prueba que no entró. */
    val sinPermiso: Boolean get() = delServidor && !trasOtroSinRespuesta && statusCode in setOf(401, 403)
}

/**
 * hz:801a9cf9:D2: OkHttp repite solo un envío si se corta la conexión, y de ahí sólo se ve la última respuesta. Si uno anterior llegó a
 * salir y se quedó sin respuesta, un «tu sesión venció» o un «sin conexión» del último no prueban que el reembolso no se hizo.
 */
private class EnviosSinRespuesta { @Volatile var hubo = false }

/** Ningún envío de este reembolso se quedó sin respuesta: no conectó, o todos los que salieron traen, entero, un «no» de NUESTRO servidor. */
class ReembolsoNoSalio(causa: IOException) : IOException(causa.message, causa)

@Serializable
data class RefundResult(
    val refundId: String? = null,
    val message: String? = null,
)

@Serializable
data class RefundItem(
    val productId: String,
    val name: String,
    val quantity: Int,
    val unitPrice: Double,
)

@Serializable
internal data class RefundRequest(
    val amount: Double,
    val reason: String,
    val method: String = "CASH",
    val items: List<RefundItem>? = null,
)

@Serializable
private data class RefundResponse(
    val success: Boolean = false,
    val refund: RefundResult? = null,
    val message: String? = null,
)

/** Item-level refund request (new associated-refund endpoint) */
@Serializable
data class AssociatedRefundItem(
    val orderItemId: String,
    val quantity: Int? = null,
)

@Serializable
internal data class AssociatedRefundRequest(
    val amount: Int? = null, // cents
    val items: List<AssociatedRefundItem>? = null,
    val restockItemIds: List<String>? = null,
    val reason: String,
    val note: String? = null,
    /**
     * Optional explicit tip portion of the refund, in cents.
     * Null => backend uses proportional split (default for payments with tip).
     * 0    => refund only the sale portion, staff tip stays intact.
     * =amount => refund only the tip (accidental tip charge case).
     */
    val tipRefundCents: Int? = null,
    /** «CASH» | «BANK_TRANSFER» | «STORE_CREDIT»; null => por el mismo medio (la llave no viaja). */
    val refundMethod: String? = null,
    /** Saldo a favor (aditivos, opcionales; nulos no viajan): a quién se abona, la llave del reintento y «Es por defecto». */
    val customerId: String? = null,
    val idempotencyKey: String? = null,
    val defective: Boolean? = null,
    /** hz:801a9cf9:D2: de qué cobro sale cada peso, tal como lo enseñó `refund/preview`. Sin ellas, la devolución de siempre. */
    val parts: List<RefundPart>? = null,
    /** Con [parts]: los reembolsos de la terminal que ya habían regresado parte de estos productos. */
    val covers: List<String>? = null,
    /** hz:801a9cf9:D2: los reembolsos de TODA la cuenta que se veían. Si ya tiene otro, el SERVIDOR lo rechaza sin escribir (409 `PACK_NEW_REFUND`). */
    val devolucionesDelFolioVistas: List<String>? = null,
    /** hz:d412f812:D4: «NINGUNA» si la caja ya se contó y su cierre sigue por subir. `null` (no viaja) = la del aparato, como siempre. */
    val cajaDelCobro: String? = null,
)

@Serializable
private data class RefundPreviewRequest(
    val items: List<AssociatedRefundItem>,
    val includeTip: Boolean,
    val refundMethod: String? = null,
    val covers: List<String>? = null,
)

@Serializable
private data class RefundPreviewResponse(val data: RefundPreview? = null)

@Serializable
private data class AssociatedRefundResponse(
    val success: Boolean = false,
    val data: AssociatedRefundData? = null,
    val message: String? = null,
    val code: String? = null,
)

@Serializable
data class AssociatedRefundData(
    val refundId: String,
    val amount: Double,
    val remainingRefundable: Double,
    val status: String,
    /** Saldo a favor (aditivo): sólo viene si la devolución fue a saldo. `null` = devolución normal o servidor anterior. */
    @Serializable(with = StoreCreditAbonoTolerante::class)
    val storeCredit: StoreCreditAbono? = null,
)

/**
 * 🔴 `explicitNulls = false` NO ES COSMÉTICO: es la causa raíz del lado cliente del
 * incidente de Testarudo del 2026-09-11 (18 respuestas 400 en 10 minutos, el cajero sin
 * poder devolverle a nadie).
 *
 * Con `encodeDefaults = true` y el `explicitNulls` por defecto, kotlinx **emite la llave
 * con `null`** para cada campo opcional que no aplica: un reembolso por importe viajaba
 * con `"items":null` y uno por artículos con `"amount":null`. El servidor validaba con
 * `if (x !== undefined && !valido(x))` y **en JSON no existe `undefined`**, así que el
 * nulo explícito entraba al guard y reventaba. El dashboard nunca lo sufrió (manda un
 * objeto plano) ni iOS (arma el diccionario con llaves condicionales) — sólo Android.
 *
 * `encodeDefaults = true` SE CONSERVA a propósito: `method = "CASH"` del reembolso no
 * asociado tiene default y el servidor lo necesita para el cajón. Y `tipRefundCents = 0`
 * sigue viajando porque 0 no es nulo — «devuelve sólo la venta, no toques la propina» y
 * «reparte tú» son cosas distintas, y confundirlas es dinero del mesero.
 *
 * Al DECODIFICAR no cambia nada: toda propiedad nulable de este archivo tiene default
 * `null`, así que «llave ausente» y «llave nula» ya significaban lo mismo. Lo fija
 * `RefundRequestJsonTest`.
 */
/**
 * Rediseño del SERVIDOR (D5): lo que esta entrada no admite (`400 NO_ADMITIDO_EN_ESTA_ENTRADA`) trae a dónde ir en `details.dondeIr`;
 * se agrega al texto del SERVIDOR para que el cajero sepa qué hacer. Cualquier otro rechazo queda igual.
 */
internal fun mensajeDelRechazoDeReembolso(mensaje: String, code: String?, cuerpo: String): String {
    if (code != "NO_ADMITIDO_EN_ESTA_ENTRADA") return mensaje
    val destinos = runCatching { org.json.JSONObject(cuerpo).optJSONObject("details")?.optJSONArray("dondeIr") }.getOrNull() ?: return mensaje
    val textos = (0 until destinos.length()).mapNotNull { DONDE_IR[destinos.optString(it)] }
    return if (textos.isEmpty()) mensaje else "$mensaje Hazlo ${textos.joinToString(" o ")}."
}

private val DONDE_IR = mapOf(
    "POS" to "desde el POS",
    "PANEL" to "desde el panel",
    "MISMO_MEDIO" to "por el mismo medio del cobro",
    "SALDO_A_FAVOR" to "a saldo a favor",
)

internal val jsonReembolsos = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

@Singleton
class RefundRepository @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
) {
    internal var baseUrl = ApiConstants.BASE_URL
    /** Lo más que tarda un envío del reembolso, sin contar el PIN. Con la sesión a medio renovar se pasa hasta 15 s: de ahí «hasta un minuto». */
    internal var topeDelEnvioMs = 45_000L

    /**
     * Issue an associated refund against an existing payment.
     * Supports either amount-based (`amountCents`) or item-based (`items`) refunds,
     * with an optional `restockItemIds` list to return inventory.
     */
    suspend fun issueAssociatedRefund(
        paymentId: String,
        reason: String,
        amountCents: Int? = null,
        items: List<AssociatedRefundItem>? = null,
        restockItemIds: List<String>? = null,
        note: String? = null,
        tipRefundCents: Int? = null,
        refundMethod: String? = null,
        /** «Es por defecto» con «Sólo saldo a favor» (`defectoParaEnvio`); null => no viaja. */
        defective: Boolean? = null,
        /** hz:79185340:D3: la misma en cada reenvío del mismo reembolso; el SERVIDOR devuelve el que ya existe en vez de otro. */
        idempotencyKey: String? = null,
        parts: List<RefundPart>? = null,
        covers: List<String>? = null,
    ): Result<AssociatedRefundData> = enviarCuerpo(
        paymentId,
        cuerpoDeReembolso(reason, amountCents, items, restockItemIds, note, tipRefundCents, refundMethod, idempotencyKey = idempotencyKey, defective = defective, parts = parts, covers = covers),
    )

    /**
     * hz:801a9cf9:D2: de qué cobros de la cuenta saldría la devolución de estos productos. No escribe nada. Se pregunta siempre CON
     * propina: no cambia de qué cobros sale, y así la casilla responde sin otra vuelta. Se rinde a los 8 s: lo que cabe en el cobro
     * abierto no la espera más.
     */
    suspend fun previewRefund(paymentId: String, pedido: PedidoDeReparto): Reparto {
        val venueId = secureStorage.venueId ?: return Reparto.Fallo(null)
        val cuerpo = jsonReembolsos.encodeToString(RefundPreviewRequest.serializer(),
            RefundPreviewRequest(pedido.items, includeTip = true, refundMethod = DEVOLVER_CON_SALDO.takeIf { pedido.aSaldo },
                covers = pedido.covers.takeIf { it.isNotEmpty() }))
        return try {
            val request = Request.Builder()
                .url("$baseUrl/mobile/venues/$venueId/payments/$paymentId/refund/preview")
                .post(cuerpo.toRequestBody("application/json".toMediaType()))
                .build()
            val (code, texto) = withContext(Dispatchers.IO) {
                clienteDeVistaPrevia.newCall(request).execute().use { it.code to (it.body?.string() ?: "") }
            }
            when (code) {
                in 200..299 -> jsonReembolsos.decodeFromString<RefundPreviewResponse>(texto).data?.let { Reparto.Listo(it) } ?: Reparto.Fallo(null)
                in 400..499 -> Reparto.Fallo(runCatching { jsonReembolsos.decodeFromString<AssociatedRefundResponse>(texto) }.getOrNull()?.message)
                else -> Reparto.Fallo(null)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Vista previa del reembolso: ${e.message}")
            Reparto.Fallo(null)
        }
    }

    private val clienteDeVistaPrevia by lazy { client.newBuilder().callTimeout(8, java.util.concurrent.TimeUnit.SECONDS).build() }

    /** El JSON del reembolso. Se guarda tal cual en `RefundPendingStore` y se reenvía con los MISMOS bytes. */
    fun cuerpoDeReembolso(
        reason: String,
        amountCents: Int? = null,
        items: List<AssociatedRefundItem>? = null,
        restockItemIds: List<String>? = null,
        note: String? = null,
        tipRefundCents: Int? = null,
        refundMethod: String? = null,
        customerId: String? = null,
        idempotencyKey: String? = null,
        defective: Boolean? = null,
        parts: List<RefundPart>? = null,
        covers: List<String>? = null,
        devolucionesDelFolioVistas: List<String>? = null,
        cajaDelCobro: String? = null,
    ): String = jsonReembolsos.encodeToString(
        AssociatedRefundRequest.serializer(),
        AssociatedRefundRequest(
            amount = amountCents,
            items = items?.takeIf { it.isNotEmpty() },
            restockItemIds = restockItemIds?.takeIf { it.isNotEmpty() },
            reason = reason,
            note = note,
            tipRefundCents = tipRefundCents,
            refundMethod = refundMethod,
            customerId = customerId,
            idempotencyKey = idempotencyKey,
            defective = defective,
            parts = parts,
            covers = covers?.takeIf { it.isNotEmpty() },
            devolucionesDelFolioVistas = devolucionesDelFolioVistas, // vacía sí viaja: «no había ninguno»
            cajaDelCobro = cajaDelCobro,
        ),
    )

    /** Manda un cuerpo ya armado (el reenvío de lo pendiente usa exactamente el que se guardó). Con [sello], sólo sale con esa sesión. */
    suspend fun enviarCuerpo(paymentId: String, body: String, sello: Long? = null): Result<AssociatedRefundData> {
        val venueId = secureStorage.venueId
            ?: return Result.failure(SesionCambiada()) // se cerró la sesión: tampoco sale
        val envios = EnviosSinRespuesta()

        return try {
            val request = Request.Builder()
                .url("$baseUrl/mobile/venues/$venueId/payments/$paymentId/refund")
                .post(body.toRequestBody("application/json".toMediaType()))
                .tag(EnviosSinRespuesta::class.java, envios)
                .apply { sello?.let { tag(SelloDePeticion::class.java, SelloDePeticion(it)) } }
                .build()

            val (code, responseBody, delServidor) = withContext(Dispatchers.IO) {
                clienteDelReembolso.conPruebaDeOrigen(request) { response, delServidor ->
                    Triple(response.code, response.body?.string() ?: "", delServidor)
                }
            }

            if (code in 200..299) {
                val parsed = runCatching {
                    jsonReembolsos.decodeFromString<AssociatedRefundResponse>(responseBody)
                }.getOrNull()
                val data = parsed?.data
                if (data != null) {
                    Log.d(TAG, "✅ Associated refund issued: $data")
                    Result.success(data)
                } else {
                    Log.d(TAG, "✅ Refund returned 2xx but no data field; response: $responseBody")
                    Result.failure(Exception("Respuesta inválida del servidor"))
                }
            } else {
                Log.e(TAG, "❌ Associated refund failed: $code - $responseBody")
                val error = runCatching { jsonReembolsos.decodeFromString<AssociatedRefundResponse>(responseBody) }.getOrNull()
                val mensaje = mensajeDelRechazoDeReembolso(error?.message ?: "Error $code", error?.code, responseBody)
                Result.failure(RefundApiException(code, mensaje, error?.code, delServidor, envios.hubo))
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ Associated refund error: ${e.message}")
            Result.failure(when {
                e !is IOException || !envios.hubo && (e is SesionSinRenovar || e is SesionCambiada) -> e
                envios.hubo -> IOException("Un envío anterior se quedó sin respuesta", e)
                else -> ReembolsoNoSalio(e)
            })
        }
    }

    /**
     * El de siempre, que además anota en [EnviosSinRespuesta] cada envío desde que sale y hasta leer ENTERO un «no» cierto: uno sin su eco lo
     * pudo contestar un intermediario, y uno cortado a la mitad no dice por qué. Con plazos cortos: la cajera no puede salir de la pantalla
     * hasta saber qué pasó. Cada plazo es de un tramo, y varias direcciones, la sesión por renovar o una respuesta a gotas los suman:
     * [topeDelEnvioMs] corta la vuelta entera, con su respuesta ya leída. Corre en otro hilo porque `cancel()` no despierta a quien busca la
     * dirección (DNS) ni a quien renueva la sesión: la caja deja de esperar a su hora, y lo cancelado ya no puede salir. Va por dentro de
     * quien pide el PIN: el tiempo del gerente no cuenta.
     */
    private val clienteDelReembolso by lazy {
        client.newBuilder().connectTimeout(10, TimeUnit.SECONDS).writeTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).addInterceptor { chain ->
            val vuelta = client.dispatcher.executorService.submit(Callable { chain.proceed(chain.request()).leidaEntera() })
            try {
                vuelta.get(topeDelEnvioMs, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                chain.call().cancel()
                throw IOException("Se acabó la espera del reembolso", e)
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
        }.addNetworkInterceptor { chain ->
            val envios = chain.request().tag(EnviosSinRespuesta::class.java)
            val antes = envios?.hubo == true
            envios?.hubo = true
            val respuesta = chain.proceed(chain.request())
            val dijoQueNo = respuesta.code in 400..499 && respuesta.code != 408 && respuesta.header(CORRELACION) == chain.request().header(CORRELACION)
            if (dijoQueNo) respuesta.leidaEntera().also { envios?.hubo = antes } else respuesta
        }.build()
    }

    private fun Response.leidaEntera(): Response = newBuilder().body(body?.let { it.bytes().toResponseBody(it.contentType()) }).build()

    /**
     * Create an unassociated refund (not tied to any existing order).
     * @param amountCents Amount in cents (converted to dollars for the API)
     * @param reason Reason for the refund
     * @param items Optional list of products being returned (for inventory restoration)
     * @return Result wrapping the RefundResult on success
     */
    suspend fun createUnassociatedRefund(
        amountCents: Int,
        reason: String,
        items: List<RefundItem> = emptyList(),
    ): Result<RefundResult> {
        val venueId = secureStorage.venueId
            ?: return Result.failure(Exception("No venue ID"))

        return try {
            // Convert cents to dollars for the API
            val amountDollars = amountCents / 100.0

            val requestBody = jsonReembolsos.encodeToString(
                RefundRequest.serializer(),
                RefundRequest(
                    amount = amountDollars,
                    reason = reason,
                    method = "CASH",
                    items = items.ifEmpty { null },
                ),
            )

            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/venues/$venueId/refunds")
                .post(requestBody.toRequestBody("application/json".toMediaType()))
                .build()

            val (responseCode, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

            if (responseCode in 200..299) {
                val result = if (body.isNotEmpty()) {
                    try {
                        jsonReembolsos.decodeFromString<RefundResponse>(body)
                    } catch (_: Exception) {
                        RefundResponse(success = true)
                    }
                } else {
                    RefundResponse(success = true)
                }

                Log.d(TAG, "✅ Unassociated refund created: amount=$amountDollars dollars, reason=$reason")
                Result.success(
                    result.refund ?: RefundResult(
                        message = result.message ?: "Reembolso procesado",
                    ),
                )
            } else {
                Log.e(TAG, "❌ Refund failed: $responseCode - $body")
                Result.failure(Exception("Error $responseCode: $body"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ Refund error: ${e.message}")
            Result.failure(e)
        }
    }
}
