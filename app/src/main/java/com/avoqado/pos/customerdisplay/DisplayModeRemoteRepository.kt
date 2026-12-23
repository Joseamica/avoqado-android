package com.avoqado.pos.customerdisplay

import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.esRechazoPorRelevo
import com.avoqado.pos.core.data.network.sello
import java.io.IOException
import java.time.Instant
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Resultado estable de la capa HTTP. Ninguna excepción de red, HTTP o decode
 * cruza este límite; la cancelación de la coroutine sí se conserva.
 */
sealed interface DisplayModeRemoteOutcome<out T> {
    data class Success<T>(val data: T) : DisplayModeRemoteOutcome<T>

    /**
     * El binding sigue siendo necesario aunque el server no tenga intención activa; y el sobre del poll (huellas,
     * capacidad, «repórtame») también, porque la pantalla del cliente lo necesita aunque no haya nada que invertir.
     */
    data class NoRequest(
        val terminalId: String,
        val signals: PollSignals = PollSignals(),
    ) : DisplayModeRemoteOutcome<Nothing>

    data class Retryable(val status: Int? = null) : DisplayModeRemoteOutcome<Nothing>

    data class Rejected(
        val status: Int,
        val code: String?,
        val message: String?,
    ) : DisplayModeRemoteOutcome<Nothing>

    /**
     * 401 sin la marca de relevo. [generacion]: el sello de la sesión con que salió la petición (hz:5e806e4b:D7, B′ v3): la pausa
     * del sondeo es de ESA sesión, nunca de la de quien entró después. `null` = la petición no llevaba sello.
     */
    data class SessionInvalid(val generacion: Long? = null) : DisplayModeRemoteOutcome<Nothing>
}

/** GET exitoso con una solicitud activa y su terminal server-bound. */
data class DisplayModeRequestBinding(
    val terminalId: String,
    val request: RemoteDisplayModeRequest,
    val signals: PollSignals = PollSignals(),
)

/** Huellas que el poll anuncia (32 hex en minúscula). `null` = el server no la mandó, o no tenía el formato. */
data class PollFingerprints(
    val customerDisplay: String? = null,
    val settings: String? = null,
    /** Varias cajas (hz:de3ca3e4:D1): cambia al abrir o cerrar la caja de ESTE aparato o al cambiarlo de caja. */
    val cajaDelAparato: String? = null,
)

/**
 * El resto del sobre del poll. Un servidor viejo no lo manda y todo queda en su default: sin huellas, sin capacidad
 * de diseño anunciada y sin pedir reporte.
 */
data class PollSignals(
    val fingerprints: PollFingerprints = PollFingerprints(),
    val designCapability: Int? = null,
    val capabilityReportRequested: Boolean = false,
    /** Varias cajas: la caja del aparato. Sólo viene junto con una huella `cajaDelAparato` válida; si no, null y no se toca nada. */
    val cajaDelAparato: com.avoqado.pos.cashdrawer.data.CajaDelAparato? = null,
)

/** El bloque de `GET …/customer-display`: la ficha cruda (se normaliza con `toFicha`) y los orígenes de imagen permitidos. */
@Serializable
data class CustomerDisplayPayload(
    val terminalId: String,
    val ficha: FichaDto,
    val imageOrigins: List<String> = emptyList(),
)

/**
 * El cuerpo del acuse. Todas las propiedades SIN default: con `encodeDefaults = false` una con default se omitiría, y
 * así los `null` viajan como `null` (el server los trata igual que omitidos).
 */
@Serializable
data class CustomerDisplayAckBody(
    val installationId: String,
    val fingerprint: String,
    val seq: Long,
    val storedAt: String,
    val shownAt: String?,
    val surface: String?,
    val imagesReady: Int,
    val imagesPending: Int,
    val imagesFailed: Int,
    val unsupportedSchema: Boolean,
)

/** `accepted` = «guardé lo que dices mostrar»; `current` dice si eso es lo vigente; `reason` sólo cuando no se aceptó. */
@Serializable
data class CustomerDisplayAckResponse(
    val accepted: Boolean,
    val current: Boolean? = null,
    val currentFingerprint: String? = null,
    val reason: String? = null,
)

/** Lo que la pantalla del cliente agrega al reporte de capacidades: qué versión de diseño entiende y qué instalación es. */
data class DesignReport(
    val designVersion: Int,
    val installationId: String,
)

private val POLL_FINGERPRINT = Regex("^[0-9a-f]{32}$")

/** La forma de toda huella del server (`canonicalHash.ts`: 32 hex del sha256). */
internal fun isPollFingerprint(value: String): Boolean = POLL_FINGERPRINT.matches(value)

/** Estado tipado que evita construir un ACK REJECTED sin resultCode. */
sealed interface DisplayModeAcknowledgement {
    data object Applied : DisplayModeAcknowledgement

    data class Rejected(
        val resultCode: DisplayModeAckResultCode,
    ) : DisplayModeAcknowledgement
}

/**
 * Adaptador exacto de los endpoints ligeros de customer display.
 *
 * Usa el [OkHttpClient] compartido sin agregar headers de identidad. De esa
 * manera auth, refresh, conectividad, supresión de errores de background y
 * `DeviceHeadersInterceptor` conservan una sola fuente de verdad.
 */
@Singleton
class DisplayModeRemoteRepository @Inject constructor(
    private val client: OkHttpClient,
    @Named("apiBaseUrl") private val baseUrlProvider: () -> String,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }
    private val jsonMediaType = "application/json".toMediaType()

    /**
     * Sin [design] el cuerpo es byte a byte el de siempre (sin las llaves nuevas). Con [design], versión de diseño e
     * instalación viajan juntas, como exige el server. La carrera entre dos instalaciones (409
     * `CUSTOMER_DISPLAY_INSTALLATION_RACE`) se reintenta en el siguiente ciclo.
     */
    suspend fun reportCapabilities(
        venueId: String,
        snapshot: DisplayCapabilitySnapshot,
        design: DesignReport? = null,
    ): DisplayModeRemoteOutcome<Unit> = execute(
        requestFactory = {
            val customerDisplay = CustomerDisplayBody(
                present = snapshot.present,
                invertible = snapshot.invertible,
            )
            val body = if (design == null) {
                json.encodeToString(
                    CapabilityReportBody(
                        customerDisplay = customerDisplay,
                        displayModeProtocolVersion = DISPLAY_MODE_PROTOCOL_VERSION,
                    ),
                )
            } else {
                json.encodeToString(
                    CapabilityReportWithDesignBody(
                        customerDisplay = customerDisplay,
                        displayModeProtocolVersion = DISPLAY_MODE_PROTOCOL_VERSION,
                        customerDisplayDesignVersion = design.designVersion,
                        installationId = design.installationId,
                    ),
                )
            }
            Request.Builder()
                .url(venueUrl(venueId).newBuilder().addPathSegment("device-capabilities").build())
                .header(ForbiddenInterceptor.BACKGROUND_HEADER, BACKGROUND_HEADER_VALUE)
                .put(body.toRequestBody(jsonMediaType))
                .build()
        },
        decodeSuccess = { DisplayModeRemoteOutcome.Success(Unit) },
    ).let { outcome ->
        if (outcome is DisplayModeRemoteOutcome.Rejected && outcome.status == 409 && outcome.code == INSTALLATION_RACE_CODE) {
            DisplayModeRemoteOutcome.Retryable(409)
        } else {
            outcome
        }
    }

    suspend fun fetchDisplayModeRequest(
        venueId: String,
    ): DisplayModeRemoteOutcome<DisplayModeRequestBinding> = execute(
        requestFactory = {
            Request.Builder()
                .url(venueUrl(venueId).newBuilder().addPathSegment("display-mode-request").build())
                .header(ForbiddenInterceptor.BACKGROUND_HEADER, BACKGROUND_HEADER_VALUE)
                // Sólo el POS de Windows lo llena (hz:a5fa2439:D1); en Android es null y la petición es la de siempre. Si
                // OkHttp lo rechaza, el sondeo sale sin él.
                .apply { ResumenDelEquipo.cabecera?.let { valor -> runCatching { header(DEVICE_DIAGNOSTICS_HEADER, valor) } } }
                .get()
                .build()
        },
        decodeSuccess = { body ->
            val envelope = json.decodeFromString<PollEnvelope>(body)
            val terminalId = requireBoundedId(envelope.data.terminalId)
            val request = envelope.data.request
            val signals = pollSignals(envelope.data)
            if (request == null) {
                DisplayModeRemoteOutcome.NoRequest(terminalId, signals)
            } else {
                val requestId = requireBoundedId(request.requestId)
                val requestedAt = Instant.parse(request.requestedAt)
                val expiresAt = Instant.parse(request.expiresAt)
                DisplayModeRemoteOutcome.Success(
                    DisplayModeRequestBinding(
                        terminalId = terminalId,
                        request = RemoteDisplayModeRequest(
                            requestId = requestId,
                            desiredInverted = request.desiredInverted,
                            status = RemoteDisplayModeRequest.STATUS_PENDING,
                            expiresAt = expiresAt,
                            requestedAt = requestedAt,
                        ),
                        signals = signals,
                    ),
                )
            }
        },
    )

    /** La ficha de ESTE aparato (`GET …/customer-display`), con los orígenes de imagen que el server permite. */
    suspend fun fetchCustomerDisplay(
        venueId: String,
    ): DisplayModeRemoteOutcome<CustomerDisplayPayload> = execute(
        requestFactory = {
            Request.Builder()
                .url(venueUrl(venueId).newBuilder().addPathSegment("customer-display").build())
                .header(ForbiddenInterceptor.BACKGROUND_HEADER, BACKGROUND_HEADER_VALUE)
                .get()
                .build()
        },
        decodeSuccess = { body -> DisplayModeRemoteOutcome.Success(customerDisplayPayload(body)) },
    )

    /**
     * El esquema se lee ANTES que el DTO: una ficha de otra versión puede cambiar el TIPO de un campo y, decodificada
     * directo, tumbaría el 2xx (Retryable para siempre). Así llega con sólo su esquema y su huella, y el sync la acusa
     * `unsupportedSchema`. Sin `schemaVersion` entero, sí es una respuesta rota (Retryable).
     */
    private fun customerDisplayPayload(body: String): CustomerDisplayPayload {
        val data = json.decodeFromString<CustomerDisplayRawEnvelope>(body).data
        val raw = data.ficha as JsonObject
        val schemaVersion = (raw["schemaVersion"] as JsonPrimitive).intOrNull ?: error("schemaVersion no es entero")
        val ficha = if (schemaVersion == SUPPORTED_SCHEMA_VERSION) {
            json.decodeFromJsonElement(FichaDto.serializer(), raw)
        } else {
            FichaDto(schemaVersion = schemaVersion, fingerprint = (raw["fingerprint"] as? JsonPrimitive)?.contentOrNull.orEmpty())
        }
        return CustomerDisplayPayload(terminalId = data.terminalId, ficha = ficha, imageOrigins = data.imageOrigins)
    }

    /** El acuse: lo que la tablet DICE tener guardado y mostrar (`PUT …/customer-display/ack`). */
    suspend fun acknowledgeCustomerDisplay(
        venueId: String,
        body: CustomerDisplayAckBody,
    ): DisplayModeRemoteOutcome<CustomerDisplayAckResponse> = execute(
        requestFactory = {
            Request.Builder()
                .url(venueUrl(venueId).newBuilder().addPathSegment("customer-display").addPathSegment("ack").build())
                .header(ForbiddenInterceptor.BACKGROUND_HEADER, BACKGROUND_HEADER_VALUE)
                .put(json.encodeToString(body).toRequestBody(jsonMediaType))
                .build()
        },
        decodeSuccess = { response ->
            DisplayModeRemoteOutcome.Success(json.decodeFromString<CustomerDisplayAckEnvelope>(response).data)
        },
    )

    suspend fun acknowledgeDisplayMode(
        venueId: String,
        terminalId: String,
        requestId: String,
        customerDisplayInverted: Boolean,
        acknowledgement: DisplayModeAcknowledgement,
    ): DisplayModeRemoteOutcome<Unit> = execute(
        requestFactory = {
            val payload = when (acknowledgement) {
                DisplayModeAcknowledgement.Applied -> AckBody(
                    customerDisplayInverted = customerDisplayInverted,
                    requestId = requestId,
                    outcome = DisplayModeAckOutcome.APPLIED.name,
                )

                is DisplayModeAcknowledgement.Rejected -> AckBody(
                    customerDisplayInverted = customerDisplayInverted,
                    requestId = requestId,
                    outcome = DisplayModeAckOutcome.REJECTED.name,
                    resultCode = acknowledgement.resultCode.name,
                )
            }
            val url = venueUrl(venueId).newBuilder()
                .addPathSegment("terminals")
                .addPathSegment(terminalId)
                .addPathSegment("display-mode")
                .build()
            Request.Builder()
                .url(url)
                .header(ForbiddenInterceptor.BACKGROUND_HEADER, BACKGROUND_HEADER_VALUE)
                .patch(json.encodeToString(payload).toRequestBody(jsonMediaType))
                .build()
        },
        decodeSuccess = { DisplayModeRemoteOutcome.Success(Unit) },
    )

    /**
     * Cada bloque del sobre se decodifica APARTE: uno roto cae a su default y nunca tumba la entrega de la solicitud
     * de inversión. `promotions` no se lee todavía (F3).
     */
    private fun pollSignals(data: PollData): PollSignals {
        val fingerprints = data.fingerprints?.let { element ->
            runCatching { json.decodeFromJsonElement(PollFingerprintsWire.serializer(), element) }.getOrNull()
        }
        return PollSignals(
            fingerprints = PollFingerprints(
                customerDisplay = fingerprints?.customerDisplay?.takeIf(::isPollFingerprint),
                settings = fingerprints?.settings?.takeIf(::isPollFingerprint),
                cajaDelAparato = fingerprints?.cajaDelAparato?.takeIf(::isPollFingerprint),
            ),
            cajaDelAparato = data.cajaDelAparato?.takeIf { fingerprints?.cajaDelAparato?.let(::isPollFingerprint) == true }?.let { element ->
                runCatching { json.decodeFromJsonElement(com.avoqado.pos.cashdrawer.data.CajaDelAparato.serializer(), element) }.getOrNull()
            },
            designCapability = data.capabilities?.let { element ->
                runCatching { json.decodeFromJsonElement(PollCapabilitiesWire.serializer(), element) }.getOrNull()
            }?.customerDisplayDesign?.takeIf { it > 0 },   // ≤ 0 = no anunciada
            capabilityReportRequested = data.capabilityReport?.let { element ->
                runCatching { json.decodeFromJsonElement(PollCapabilityReportWire.serializer(), element) }.getOrNull()
            }?.requested ?: false,
        )
    }

    private fun venueUrl(venueId: String): HttpUrl {
        val base = baseUrlProvider().toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid API base URL")
        return base.newBuilder()
            .addPathSegment("mobile")
            .addPathSegment("venues")
            .addPathSegment(venueId)
            .build()
    }

    private suspend fun <T> execute(
        requestFactory: () -> Request,
        decodeSuccess: (String) -> DisplayModeRemoteOutcome<T>,
    ): DisplayModeRemoteOutcome<T> = try {
        val request = requestFactory()
        val response = awaitHttpResult(request)
        when {
            response.bodyTooLarge -> DisplayModeRemoteOutcome.Retryable(response.status)
            response.status in 200..299 -> try {
                decodeSuccess(response.body)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                DisplayModeRemoteOutcome.Retryable(response.status)
            }

            // hz:5e806e4b:D7 (B′): un 401 «fue un relevo» (otra persona entró con su PIN) no es una sesión inválida: se reintenta,
            // y la siguiente vuelta sale con la sesión de quien entró. Cerrar o no la sesión lo decide sólo el autenticador.
            response.status == 401 ->
                if (esRechazoPorRelevo(response.body)) DisplayModeRemoteOutcome.Retryable(response.status)
                else DisplayModeRemoteOutcome.SessionInvalid(response.sello)
            response.status == 408 || response.status == 429 || response.status >= 500 ->
                DisplayModeRemoteOutcome.Retryable(response.status)

            response.status in 400..499 -> {
                val error = parseServerError(response.body)
                DisplayModeRemoteOutcome.Rejected(
                    status = response.status,
                    code = error.code,
                    message = error.message,
                )
            }

            else -> DisplayModeRemoteOutcome.Retryable(response.status)
        }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: IOException) {
        DisplayModeRemoteOutcome.Retryable()
    } catch (_: Exception) {
        DisplayModeRemoteOutcome.Retryable()
    }

    /**
     * Puente coroutine-aware sobre OkHttp async. Cancelar background/logout
     * cancela el socket real, no sólo la coroutine que estaba esperando a
     * `execute()` bloqueante.
     */
    private suspend fun awaitHttpResult(request: Request): HttpResult =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, error: IOException) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(error)
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result = try {
                            response.use { httpResponse ->
                                val boundedBody = readBoundedBody(httpResponse.body)
                                HttpResult(
                                    status = httpResponse.code,
                                    body = boundedBody.body,
                                    bodyTooLarge = boundedBody.tooLarge,
                                    sello = httpResponse.request.sello,
                                )
                            }
                        } catch (cancellation: CancellationException) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(cancellation)
                            }
                            return
                        } catch (error: Exception) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(error)
                            }
                            return
                        }
                        if (continuation.isActive) continuation.resume(result)
                    }
                },
            )
        }

    private fun requireBoundedId(value: String): String {
        require(value.isNotBlank() && value.length <= MAX_SERVER_ID_LENGTH)
        return value
    }

    /**
     * Retains at most 64 KiB + one sentinel byte for decode. The lightweight
     * endpoints only return tiny JSON envelopes; anything larger is a
     * transient/invalid response and must not allocate an unbounded String.
     * Okio may prefetch the remainder of its current small source segment, but
     * that buffer is closed immediately and never converted into the payload.
     */
    private fun readBoundedBody(body: ResponseBody?): BoundedBody {
        if (body == null) return BoundedBody(body = "", tooLarge = false)
        val declaredLength = body.contentLength()
        if (declaredLength > MAX_RESPONSE_BODY_BYTES) {
            return BoundedBody(body = "", tooLarge = true)
        }

        val source = body.source()
        val buffer = Buffer()
        var remaining = MAX_RESPONSE_BODY_BYTES + 1L
        while (remaining > 0L) {
            val read = source.read(buffer, remaining)
            if (read == -1L) {
                return BoundedBody(body = buffer.readUtf8(), tooLarge = false)
            }
            remaining -= read
        }
        return BoundedBody(body = "", tooLarge = true)
    }

    private fun parseServerError(body: String): ServerError {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: return ServerError(null, null)
        val nested = root["error"] as? JsonObject
        val code = root.stringValue("code") ?: nested?.stringValue("code")
        val message = root.stringValue("message")
            ?: nested?.stringValue("message")
            ?: root["error"]?.let { value ->
                runCatching { value.jsonPrimitive.contentOrNull }.getOrNull()
            }
        return ServerError(
            code = code?.take(MAX_ERROR_CODE_LENGTH),
            message = message?.take(MAX_ERROR_MESSAGE_LENGTH),
        )
    }

    private fun JsonObject.stringValue(key: String): String? =
        runCatching { get(key)?.jsonPrimitive?.contentOrNull }.getOrNull()

    private data class HttpResult(
        val status: Int,
        val body: String,
        val bodyTooLarge: Boolean,
        /** El sello de la sesión con que salió la petición (lo pone `AuthInterceptor`). */
        val sello: Long? = null,
    )

    private data class BoundedBody(
        val body: String,
        val tooLarge: Boolean,
    )

    private data class ServerError(val code: String?, val message: String?)

    @Serializable
    private data class CustomerDisplayBody(
        val present: Boolean,
        val invertible: Boolean,
    )

    @Serializable
    private data class CapabilityReportBody(
        val customerDisplay: CustomerDisplayBody,
        val displayModeProtocolVersion: Int,
    )

    /** Propiedades SIN default: con `encodeDefaults = false` una con default se omitiría y el server la pide junto a la otra. */
    @Serializable
    private data class CapabilityReportWithDesignBody(
        val customerDisplay: CustomerDisplayBody,
        val displayModeProtocolVersion: Int,
        val customerDisplayDesignVersion: Int,
        val installationId: String,
    )

    @Serializable
    private data class CustomerDisplayAckEnvelope(val data: CustomerDisplayAckResponse)

    @Serializable
    private data class CustomerDisplayRawEnvelope(val data: CustomerDisplayRawPayload)

    @Serializable
    private data class CustomerDisplayRawPayload(
        val terminalId: String,
        val ficha: JsonElement,
        val imageOrigins: List<String> = emptyList(),
    )

    @Serializable
    private data class PollEnvelope(val data: PollData)

    @Serializable
    private data class PollData(
        val terminalId: String,
        val request: PollRequest?,
        // Se leen crudos y se decodifican aparte (ver `pollSignals`): un bloque roto no rompe el sobre.
        val fingerprints: JsonElement? = null,
        val capabilities: JsonElement? = null,
        val capabilityReport: JsonElement? = null,
        val cajaDelAparato: JsonElement? = null,
    )

    @Serializable
    private data class PollFingerprintsWire(
        val customerDisplay: String? = null,
        val settings: String? = null,
        val cajaDelAparato: String? = null,
    )

    @Serializable
    private data class PollCapabilitiesWire(val customerDisplayDesign: Int? = null)

    @Serializable
    private data class PollCapabilityReportWire(val requested: Boolean = false)

    @Serializable
    private data class PollRequest(
        val requestId: String,
        val desiredInverted: Boolean,
        val requestedAt: String,
        val expiresAt: String,
    )

    @Serializable
    private data class AckBody(
        val customerDisplayInverted: Boolean,
        val requestId: String,
        val outcome: String,
        val resultCode: String? = null,
    )

    private companion object {
        const val DISPLAY_MODE_PROTOCOL_VERSION = 1
        const val INSTALLATION_RACE_CODE = "CUSTOMER_DISPLAY_INSTALLATION_RACE"
        const val BACKGROUND_HEADER_VALUE = "1"
        const val DEVICE_DIAGNOSTICS_HEADER = "x-device-diagnostics"
        const val MAX_SERVER_ID_LENGTH = 128
        const val MAX_RESPONSE_BODY_BYTES = 64L * 1024L
        const val MAX_ERROR_CODE_LENGTH = 128
        const val MAX_ERROR_MESSAGE_LENGTH = 512
    }
}
