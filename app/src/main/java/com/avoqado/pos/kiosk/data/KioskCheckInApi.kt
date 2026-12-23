package com.avoqado.pos.kiosk.data

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.conSello
import com.avoqado.pos.core.util.tiposLeidos
import com.avoqado.pos.kiosk.domain.CoachResultado
import com.avoqado.pos.kiosk.domain.KioskPerson
import com.avoqado.pos.kiosk.domain.KioskPurchase
import com.avoqado.pos.kiosk.domain.KioskPurchaseItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/** hz:d46b99a0: la app se anuncia con esto; el SERVIDOR sólo manda nombres y pide el código a quien lo trae. */
internal const val KIOSK_CAPABILITIES = "checkin-code-v1"

/** Sólo las rutas de la app nueva. La cola de toques guardados por la versión anterior NO lo manda (el SERVIDOR la sigue como hoy). */
private fun Request.Builder.conCapacidad(): Request.Builder = header("x-kiosk-capabilities", KIOSK_CAPABILITIES)

/**
 * El respaldo del kiosco: "no aparezco en la lista".
 *
 * La lista de la clase resuelve el caso normal. Esto resuelve a quien no está en ella —
 * reservó a otro nombre, se apuntó por otro canal, o llegó cuando la lista ya se cerró.
 *
 * 🔴 **El servidor no dice NADA hasta que el check-in funciona.** Un teléfono sin reserva
 * ahora mismo devuelve exactamente lo mismo que uno que no existe: un 404 genérico. Es lo
 * que impide que esta pantalla —que está en la entrada, sin sesión de nadie— se use para
 * averiguar quién viene hoy. El límite de intentos también vive allá, y es durable.
 */
@Singleton
class KioskCheckInApi @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
    @Named("apiBaseUrl") private val baseUrlProvider: () -> String,
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonMedia = "application/json".toMediaType()

    /**
     * La lista y el check-in del kiosco: el MISMO cliente de la app (sesión, `ForbiddenInterceptor`, conexiones) con un
     * tope total de 10 s por llamada. Con WiFi sin datos la persona no espera 30 s por su ✓; el tope sale como
     * `InterruptedIOException` (sin red): la fila se queda sin gastar intento.
     */
    internal val kioskClient: OkHttpClient by lazy { client.newBuilder().callTimeout(10, TimeUnit.SECONDS).build() }

    /**
     * Pedir y confirmar el código (Codex r4–r6 #7): el mismo cliente del kiosco SIN el registro de cuerpos, igual que el
     * checador, el PIN de gerente y las tarjetas de regalo. El cuerpo de confirmar lleva el código.
     */
    internal val codeClient: OkHttpClient by lazy {
        // Por la regla compartida, no por un tipo: el registro de red de `develop` va envuelto (`RegistroDeRed`) y quitarlo
        // sólo como HttpLoggingInterceptor lo dejaba escribir el código en depuración (CI de #366, 29-nov).
        kioskClient.newBuilder().apply { interceptors().removeAll { com.avoqado.pos.core.di.esRegistroDeRed(it) } }.build()
    }

    /** Lo mínimo para pintar la confirmación. Sólo llega DESPUÉS de un check-in bueno. */
    data class Confirmed(
        val reservationId: String?,
        val alreadyCheckedIn: Boolean,
        val displayName: String,
        val title: String,
        val staffLabel: String?,
        /** «Tapete 4»: desde la asistencia verificada lo manda el servidor (la lista ya no trae lugares). */
        val spotLabel: String? = null,
    )

    /** "No hay nada que casar" ≠ "se cayó la red": la pantalla dice cosas distintas. */
    class NotFound : Exception("Sin coincidencia")

    /** Demasiados intentos. El tope es del servidor y es durable. */
    class TooManyAttempts : Exception("Demasiados intentos")

    /** 422 `CHECK_IN_OUTSIDE_WINDOW`: la hora del toque cae fuera de la ventana de la reserva. */
    class OutsideWindow(message: String? = null) : Exception(message)

    /** Cualquier otra respuesta HTTP que no es éxito, con el texto del SERVIDOR (lo que la cuarentena enseña). */
    class Rejected(
        val status: Int,
        message: String,
        val code: String? = null,
        /** `details.attemptsLeft` de los errores del código (null si el SERVIDOR no lo manda). */
        val attemptsLeft: Int? = null,
        val checkedInNow: Boolean? = null,
    ) : Exception(message)

    /** 422 `KIOSK_CODE_WRONG`: el código no coincide; quedan [attemptsLeft] intentos. */
    class WrongCode(val attemptsLeft: Int, val checkedInNow: Boolean, message: String? = null) : Exception(message)

    /** 409 `KIOSK_CODE_LOCKED`: ya no quedan intentos (o el código ya se usó): que lo registren en el mostrador. */
    class CodeLocked(message: String? = null) : Exception(message)

    /** 409 `KIOSK_CODE_CONTACT_CHANGED`: el personal cambió el contacto después de reservar: mostrador. */
    class ContactChanged(message: String? = null) : Exception(message)

    /** 409 `KIOSK_CLASS_CHANGED`: la reserva ya no está en la clase que se ve en pantalla (Codex r4 #3): se refresca la lista. */
    class ClassChanged(message: String? = null) : Exception(message)

    /** 409 `KIOSK_PACK_CHANGED`: el precio o la vigencia del paquete cambiaron desde que el kiosco los enseñó. */
    class PackChanged(message: String? = null) : Exception(message)

    /** 422 `PIN_INCORRECTO` del Coach. Nunca 401: un 401 tumbaría la sesión de la D3 (contratos §1). */
    class WrongPin : Exception("PIN incorrecto")

    /** 429 `DEMASIADOS_INTENTOS`: el tope de PIN malos de la sucursal (todos sus aparatos). */
    class TooManyPins(val retryAfterSeconds: Int) : Exception("Demasiados intentos")

    /** 409 `PHOTO_REQUIRED`: el negocio pide foto al checar; se hace en el mostrador. */
    class PhotoRequired(message: String) : Exception(message)

    /** Lo que contestó `coach-clock` (contratos §1). */
    data class CoachClock(val result: CoachResultado, val firstName: String, val at: String?, val staleStartedAt: String?)

    /** Respuesta de «pedir código». */
    sealed interface CodeRequest {
        data class Sent(
            val phoneHint: String?,
            val emailHint: String?,
            val whatsapp: Boolean,
            val email: Boolean,
            val attemptsLeft: Int,
            val deliveriesLeft: Int,
            val resendInMs: Long,
            val reused: Boolean,
            /** Con `reused`: en cuántos segundos se puede pedir otro (Codex r4 #9). */
            val retryInSeconds: Int? = null,
        ) : CodeRequest

        data class NotSent(val reason: String) : CodeRequest
        data object AlreadyCheckedIn : CodeRequest
    }

    /** Lo mínimo para pintar la confirmación con código. */
    data class CodeConfirmed(
        val alreadyCheckedIn: Boolean,
        val checkedInNow: Boolean,
        val attemptsLeft: Int,
        val displayName: String,
        val spotLabel: String?,
    )

    /**
     * La clase del kiosco ahora mismo, o null si no hay ninguna en ventana. La ventana la calcula el SERVIDOR (0.e):
     * aquí no se manda ningún rango ni se usa la hora del aparato.
     */
    suspend fun roster(): Result<KioskRosterDto?> = withContext(Dispatchers.IO) {
        runCatching {
            val venueId = secureStorage.venueId ?: error("No venue")
            val first = rosterPage(venueId, null, null) ?: return@runCatching null
            // La lista llega por páginas: se piden hasta que el SERVIDOR deja de dar cursor. Una que falla tumba la consulta
            // entera (se queda la lista anterior, como sin red). ponytail: sin tope de páginas; sólo se corta si el cursor no avanza.
            val people = first.dto.people.toMutableList()
            var cursor = first.nextCursor
            while (cursor != null) {
                val sessionId = first.dto.classSessionId ?: error("Lista sin clase")
                val page = rosterPage(venueId, sessionId, cursor) ?: error("La clase ya no está en la lista")
                people += page.dto.people
                if (page.nextCursor == cursor) error("Cursor repetido")
                cursor = page.nextCursor
            }
            first.dto.copy(people = people)
        }
    }

    private class RosterPage(val dto: KioskRosterDto, val nextCursor: String?)

    private fun rosterPage(venueId: String, classSessionId: String?, cursor: String?): RosterPage? {
        val url = "${baseUrlProvider()}/mobile/venues/$venueId/kiosk/roster".toHttpUrl().newBuilder().apply {
            if (classSessionId != null) addQueryParameter("classSessionId", classSessionId)
            if (cursor != null) addQueryParameter("cursor", cursor)
        }.build()
        val req = Request.Builder()
            .url(url)
            .conCapacidad()
            // Corre sola cada 15 s en la pantalla del cliente: un 403 no puede abrirle un diálogo al cajero.
            .header(ForbiddenInterceptor.BACKGROUND_HEADER, "1")
            .get()
            .build()
        return kioskClient.newCall(req).execute().use { res ->
            val body = res.body?.string().orEmpty()
            if (!res.isSuccessful) throw rejected(res.code, body)
            val roster = json.parseToJsonElement(body).jsonObject["roster"] as? JsonObject ?: return@use null
            val dto = KioskRosterDto(
                classTitle = roster.text("classTitle") ?: "Tu clase",
                startsAt = roster.text("startsAt").orEmpty(),
                staffFirstName = roster.text("staffFirstName"),
                people = roster["people"]?.jsonArray.orEmpty().map { it.jsonObject }.map { p ->
                    KioskPerson(
                        reservationId = p.text("reservationId") ?: error("Persona sin reserva"),
                        displayName = p.text("displayName") ?: "Invitada",
                        checkedIn = p["checkedIn"]?.jsonPrimitive?.booleanOrNull == true,
                        spotLabel = p.text("spotLabel"),
                        partySize = p.text("partySize")?.toIntOrNull() ?: 1,
                        phoneHint = p.text("phoneHint"),
                        emailHint = p.text("emailHint"),
                    )
                },
                // Sin cierre no hay forma de guardar una llegada sin red: es falla, no una lista que nunca caduca.
                closesAt = roster.text("closesAt") ?: error("Lista sin cierre"),
                closesInMs = roster["closesInMs"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: error("Lista sin cierre"),
                // Un servidor viejo no trae los conteos: se cuentan de su lista.
                arrivedCount = roster["arrivedCount"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(),
                expectedCount = roster["expectedCount"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(),
                classSessionId = roster.text("classSessionId"),
            )
            RosterPage(dto, roster.text("nextCursor"))
        }
    }

    /**
     * Pide (o «Reenvía») el código de llegada de [reservationId]: `POST …/code` con la clase que se ve en pantalla
     * (`{classSessionId}`, Codex r4 #3). Corre con el tope de 10 s.
     * 409 `KIOSK_CLASS_CHANGED` ⇒ [ClassChanged]; 429 y cualquier otro rechazo ⇒ [Rejected]; red ⇒ `IOException` tal cual.
     */
    suspend fun requestCode(reservationId: String, classSessionId: String?): Result<CodeRequest> = withContext(Dispatchers.IO) {
        runCatching {
            val venueId = secureStorage.venueId ?: error("No venue")
            val payload = buildJsonObject { put("classSessionId", JsonPrimitive(classSessionId)) }
            val req = Request.Builder()
                .url("${baseUrlProvider()}/mobile/venues/$venueId/kiosk/reservations/$reservationId/code")
                .conCapacidad()
                .post(json.encodeToString(JsonObject.serializer(), payload).toRequestBody(jsonMedia))
                .build()
            codeClient.newCall(req).execute().use { res ->
                val body = res.body?.string().orEmpty()
                if (!res.isSuccessful) throw claseCambiada(rejected(res.code, body))
                val root = json.parseToJsonElement(body).jsonObject
                when (root.text("outcome")) {
                    "SENT" -> {
                        val canales = root["channels"] as? JsonObject
                        CodeRequest.Sent(
                            phoneHint = root.text("phoneHint"),
                            emailHint = root.text("emailHint"),
                            whatsapp = canales?.get("whatsapp")?.jsonPrimitive?.booleanOrNull == true,
                            email = canales?.get("email")?.jsonPrimitive?.booleanOrNull == true,
                            attemptsLeft = root.text("attemptsLeft")?.toIntOrNull() ?: error("Sin intentos"),
                            deliveriesLeft = root.text("deliveriesLeft")?.toIntOrNull() ?: error("Sin envíos"),
                            resendInMs = root.text("resendInMs")?.toLongOrNull() ?: error("Sin espera"),
                            reused = root["reused"]?.jsonPrimitive?.booleanOrNull == true,
                            retryInSeconds = root.text("retryInSeconds")?.toIntOrNull(),
                        )
                    }
                    "NOT_SENT" -> CodeRequest.NotSent(root.text("reason") ?: "NO_SALIO")
                    "ALREADY_CHECKED_IN" -> CodeRequest.AlreadyCheckedIn
                    else -> error("Respuesta desconocida")
                }
            }
        }
    }

    /**
     * Registra la llegada con el código de 2 dígitos por su ruta PROPIA (`…/code/confirm`, Codex r4 #1: la de check-in por
     * reserva sigue sólo para la cola vieja). [attemptId] lo genera quien llama y se REUSA al reintentar el mismo intento
     * (el SERVIDOR contesta lo de la primera vez sin gastar otro). [classSessionId] es la clase que se ve en pantalla.
     *
     * 422 `KIOSK_CODE_WRONG` ⇒ [WrongCode]; 409 `KIOSK_CODE_LOCKED` ⇒ [CodeLocked]; 409 `KIOSK_CODE_CONTACT_CHANGED` ⇒
     * [ContactChanged]; 409 `KIOSK_CLASS_CHANGED` ⇒ [ClassChanged]; cualquier otro rechazo ⇒ [Rejected]; red ⇒ `IOException`.
     */
    suspend fun confirmCode(reservationId: String, code: String, attemptId: String, classSessionId: String?): Result<CodeConfirmed> =
        withContext(Dispatchers.IO) {
            runCatching {
                val venueId = secureStorage.venueId ?: error("No venue")
                val payload = buildJsonObject {
                    put("attemptId", JsonPrimitive(attemptId))
                    put("code", JsonPrimitive(code))
                    put("classSessionId", JsonPrimitive(classSessionId))
                }
                val req = Request.Builder()
                    .url("${baseUrlProvider()}/mobile/venues/$venueId/kiosk/reservations/$reservationId/code/confirm")
                    .conCapacidad()
                    .post(json.encodeToString(JsonObject.serializer(), payload).toRequestBody(jsonMedia))
                    .build()
                codeClient.newCall(req).execute().use { res ->
                    val body = res.body?.string().orEmpty()
                    if (!res.isSuccessful) {
                        val e = rejected(res.code, body)
                        when {
                            res.code == 422 && e.code == "KIOSK_CODE_WRONG" -> throw WrongCode(e.attemptsLeft ?: 0, e.checkedInNow == true, e.message)
                            res.code == 409 && e.code == "KIOSK_CODE_LOCKED" -> throw CodeLocked(e.message)
                            res.code == 409 && e.code == "KIOSK_CODE_CONTACT_CHANGED" -> throw ContactChanged(e.message)
                            else -> throw claseCambiada(e)
                        }
                    }
                    val root = json.parseToJsonElement(body).jsonObject
                    val display = root["display"] as? JsonObject
                    CodeConfirmed(
                        alreadyCheckedIn = root.text("outcome") == "ALREADY_CHECKED_IN",
                        checkedInNow = root["checkedInNow"]?.jsonPrimitive?.booleanOrNull == true,
                        attemptsLeft = root.text("attemptsLeft")?.toIntOrNull() ?: 0,
                        displayName = display?.text("displayName") ?: "Tú",
                        spotLabel = display?.text("spotLabel"),
                    )
                }
            }
        }

    /**
     * El Coach de un paso (contratos §1): `POST …/kiosk/coach-clock {pin, actionId}`. El SERVIDOR decide entrar o salir y lo
     * aplica en el mismo toque; el mismo [actionId] repetido devuelve la primera respuesta sin escribir otra vez, así que quien
     * llama reintenta con el MISMO cuerpo si se pierde la respuesta.
     *
     * [sesion] es la de [KioskCheckInApi.sesion] al tocar «Registrar»: las dos peticiones van a SU sucursal (correcciones r5 #35).
     *
     * Por [codeClient]: el cuerpo lleva el PIN y no se registra. Como tarea de fondo: lo toca alguien en la pantalla de las
     * alumnas, y un 403 no puede abrirle un diálogo al cajero. 422 ⇒ [WrongPin]; 429 ⇒ [TooManyPins]; 409 `PHOTO_REQUIRED` ⇒
     * [PhotoRequired]; otro rechazo ⇒ [Rejected]; red ⇒ `IOException` tal cual.
     */
    suspend fun coachClock(pin: String, actionId: String, sesion: Pair<Long, String?>): Result<CoachClock> = withContext(Dispatchers.IO) {
        runCatching {
            val venueId = sesion.second ?: error("No venue")
            val payload = buildJsonObject {
                put("pin", JsonPrimitive(pin))
                put("actionId", JsonPrimitive(actionId))
            }
            val req = Request.Builder()
                .url("${baseUrlProvider()}/mobile/venues/$venueId/kiosk/coach-clock")
                .conCapacidad()
                .header(ForbiddenInterceptor.BACKGROUND_HEADER, "1")
                // Codex código r6 #35: con la generación del toque. Si mientras tanto alguien entró o salió («Cambiar usuario»),
                // `AuthInterceptor` no la deja salir con la sesión de otra persona (`SesionCambiada`, que aquí es «No supimos»).
                .conSello(sesion.first)
                .post(json.encodeToString(JsonObject.serializer(), payload).toRequestBody(jsonMedia))
                .build()
            codeClient.newCall(req).execute().use { res ->
                val body = res.body?.string().orEmpty()
                if (!res.isSuccessful) {
                    val e = rejected(res.code, body)
                    when {
                        res.code == 422 && e.code == "PIN_INCORRECTO" -> throw WrongPin()
                        res.code == 429 -> throw TooManyPins(
                            runCatching { json.parseToJsonElement(body).jsonObject.text("retryAfterSeconds")?.toIntOrNull() }.getOrNull()
                                ?: res.header("Retry-After")?.toIntOrNull()
                                ?: 60,
                        )
                        res.code == 409 && e.code == "PHOTO_REQUIRED" -> throw PhotoRequired(e.message ?: "Hazlo en el mostrador")
                        else -> throw e
                    }
                }
                val root = json.parseToJsonElement(body).jsonObject
                CoachClock(
                    result = CoachResultado.entries.firstOrNull { it.name == root.text("result") } ?: error("Resultado desconocido"),
                    firstName = root.text("firstName").orEmpty(),
                    at = root.text("at"),
                    staleStartedAt = root.text("staleStartedAt"),
                )
            }
        }
    }

    /** Con qué sesión sale un toque: su generación (sube al entrar, salir o cambiar de sucursal) y su sucursal. */
    fun sesion(): Pair<Long, String?> = secureStorage.generacion to secureStorage.venueId

    /**
     * Registra la llegada de [reservationId] en la sucursal [venueId] de la FILA (no la de la sesión: la llegada pudo
     * guardarse en otra). Manda el cierre que vio la persona, tal cual vino del servidor, y lo que faltaba para él; el
     * servidor reconstruye la hora del toque con eso. Sólo la llama el reintentador: un solo mensajero.
     *
     * Red caída ⇒ la `IOException` tal cual, sin envolver (la fila se queda y se manda sola).
     *
     * D4: si el SERVIDOR corrigió un «No asistió» con esta llegada (o ya lo había hecho y sigue sin resolver), devuelve
     * su `correction`; si no, null. Un cuerpo que no se entiende NUNCA convierte el éxito en falla: da null.
     */
    suspend fun checkInReservation(
        venueId: String,
        reservationId: String,
        closesAt: String,
        msBeforeClose: Long,
    ): Result<KioskTap.Correction?> =
        withContext(Dispatchers.IO) {
            runCatching {
                val payload = buildJsonObject {
                    put("closesAt", JsonPrimitive(closesAt))
                    put("msBeforeClose", JsonPrimitive(msBeforeClose))
                }
                val req = Request.Builder()
                    .url("${baseUrlProvider()}/mobile/venues/$venueId/kiosk/reservations/$reservationId/check-in")
                    // De fondo: lo dispara una fila, no un dedo del cajero. Un 403 va a la cuarentena, sin diálogo.
                    .header(ForbiddenInterceptor.BACKGROUND_HEADER, "1")
                    .post(json.encodeToString(JsonObject.serializer(), payload).toRequestBody(jsonMedia))
                    .build()
                kioskClient.newCall(req).execute().use { res ->
                    if (res.isSuccessful) {
                        return@use runCatching {
                            val c = json.parseToJsonElement(res.body?.string().orEmpty()).jsonObject["correction"] as? JsonObject
                            c?.let { json.decodeFromJsonElement(KioskTap.Correction.serializer(), it) }
                        }.getOrNull()
                    }
                    val error = rejected(res.code, res.body?.string().orEmpty())
                    if (res.code == 422 && error.code == "CHECK_IN_OUTSIDE_WINDOW") throw OutsideWindow(error.message)
                    throw error
                }
            }
        }

    /** El error del servidor viene como `{ message, code }` en la raíz (`app.ts`, manejador de `AppError`). */
    private fun rejected(status: Int, body: String): Rejected {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
        val details = root?.get("details") as? JsonObject
        return Rejected(
            status,
            root?.text("message") ?: "HTTP $status",
            root?.text("code"),
            attemptsLeft = details?.text("attemptsLeft")?.toIntOrNull(),
            checkedInNow = (details?.get("checkedInNow") as? JsonPrimitive)?.booleanOrNull,
        )
    }

    private fun claseCambiada(e: Rejected): Exception =
        if (e.status == 409 && e.code == "KIOSK_CLASS_CHANGED") ClassChanged(e.message) else e

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    /**
     * El teléfono (o código) tecleado. [venueId] de la FILA cuando lo manda la cola (la sesión pudo cambiar de sucursal);
     * [occurredAt] y [opId] van juntos: la hora estimada del servidor al teclear y el id de la llegada (ver [KioskPhone]).
     *
     * 404 ⇒ [NotFound]; 429 ⇒ [TooManyAttempts]; otro rechazo ⇒ [Rejected] con el texto del servidor; red ⇒ `IOException`.
     */
    suspend fun checkIn(
        identifier: String,
        venueId: String? = null,
        occurredAt: String? = null,
        opId: String? = null,
    ): Result<Confirmed> = withContext(Dispatchers.IO) {
        runCatching {
            val venue = venueId ?: secureStorage.venueId ?: error("No venue")
            val payload = buildJsonObject {
                put("identifier", JsonPrimitive(identifier))
                put("stationKey", JsonPrimitive("B"))
                if (occurredAt != null && opId != null) {
                    put("occurredAt", JsonPrimitive(occurredAt))
                    put("opId", JsonPrimitive(opId))
                }
            }
            val req = Request.Builder()
                .url("${baseUrlProvider()}/mobile/venues/$venue/kiosk/check-in")
                .apply { if (venueId != null) header(ForbiddenInterceptor.BACKGROUND_HEADER, "1") }
                .post(json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), payload).toRequestBody(jsonMedia))
                .build()

            // El MISMO tope de 10 s que la lista: con WiFi sin datos, quien teclea no espera 30 s para saber que se guardó.
            kioskClient.newCall(req).execute().use { res ->
                val body = res.body?.string().orEmpty()
                if (res.code == 404) throw NotFound()
                if (res.code == 429) throw TooManyAttempts()
                if (!res.isSuccessful) throw rejected(res.code, body)

                val root = json.parseToJsonElement(body).jsonObject
                val display = root["display"]?.jsonObject
                Confirmed(
                    reservationId = root["reservationId"]?.jsonPrimitive?.contentOrNull,
                    alreadyCheckedIn = root["outcome"]?.jsonPrimitive?.contentOrNull == "ALREADY_CHECKED_IN",
                    displayName = display?.get("displayName")?.jsonPrimitive?.contentOrNull ?: "Tú",
                    title = display?.get("title")?.jsonPrimitive?.contentOrNull ?: "Tu clase",
                    staffLabel = display?.get("staffLabel")?.jsonPrimitive?.contentOrNull,
                    spotLabel = (display?.get("spotLabel") as? JsonPrimitive)?.contentOrNull,
                )
            }
        }
    }

    /** Un paquete comprable, con su precio de CATÁLOGO. El kiosco nunca lo cambia. */
    data class Pack(
        val id: String,
        val name: String,
        val priceCents: Int,
        val detail: String?,
        val validityDays: Int?,
        /** hz:79185340:D6: lo que mandó el SERVIDOR (`validityStartsOnFirstClass`); null = no lo mandó (SERVIDOR viejo). */
        val startsOnFirstClass: Boolean? = null,
        /** hz:05efe1a4:D3: los tipos de lo que trae; null = no los mandó. */
        val productTypes: List<String?>? = null,
    )

    /** Lo que el kiosco puede ofrecer. El precio sale del catálogo, no de la pantalla. */
    suspend fun packs(): Result<List<Pack>> = withContext(Dispatchers.IO) {
        runCatching {
            val venueId = secureStorage.venueId ?: error("No venue")
            val req = Request.Builder()
                .url("${baseUrlProvider()}/mobile/venues/$venueId/kiosk/packs")
                .conCapacidad()
                .get()
                .build()
            client.newCall(req).execute().use { res ->
                val body = res.body?.string().orEmpty()
                if (!res.isSuccessful) error("HTTP ${res.code}")
                json.parseToJsonElement(body).jsonObject["packs"]?.jsonArray.orEmpty()
                    .map { it.jsonObject }
                    .map { p ->
                        // El precio llega en PESOS del catálogo; aquí se pasa a centavos
                        // una sola vez, para que la pantalla no haga aritmética de dinero.
                        val pesos = p["price"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: 0.0
                        Pack(
                            id = p["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            name = p["name"]?.jsonPrimitive?.contentOrNull ?: "Paquete",
                            priceCents = Math.round(pesos * 100).toInt(),
                            detail = p["description"]?.jsonPrimitive?.contentOrNull,
                            validityDays = p["validityDays"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(),
                            startsOnFirstClass = (p["validityStartsOnFirstClass"] as? JsonPrimitive)?.booleanOrNull,
                            productTypes = tiposLeidos(objetos(p["items"]).flatMap(::tiposDelRenglon)),
                        )
                    }
            }
        }
    }

    /**
     * Enlace de pago para enseñarlo como QR. El cobro ocurre en el TELÉFONO del cliente:
     * el kiosco nunca ve la tarjeta.
     *
     * 🔴 Lleva el teléfono (E.164) para que las clases caigan a SU nombre: sin contacto, Stripe
     * cobraba y el servidor no podía entregar (D3 del pizarrón). Sin `url` o sin `sessionId` es
     * falla: nunca se pinta un QR vacío.
     */
    suspend fun packCheckout(
        packId: String,
        phone: String,
        shownPriceCents: Int,
        shownValidityDays: Int?,
        shownStartsOnFirstClass: Boolean? = null,
    ): Result<PackCheckout> = withContext(Dispatchers.IO) {
        runCatching {
            val venueId = secureStorage.venueId ?: error("No venue")
            val payload = buildJsonObject {
                put("packId", JsonPrimitive(packId))
                put("phone", JsonPrimitive(phone))
                // Lo que el kiosco enseñó: si cambió en el catálogo, el SERVIDOR contesta 409 «El paquete cambió».
                put(
                    "shown",
                    buildJsonObject {
                        put("priceCents", JsonPrimitive(shownPriceCents))
                        put("validityDays", shownValidityDays?.let { JsonPrimitive(it) } ?: JsonNull)
                        // hz:79185340:D6: sólo si el SERVIDOR mandó la modalidad; un SERVIDOR viejo recibe el cuerpo de siempre.
                        shownStartsOnFirstClass?.let { put("startsOnFirstClass", JsonPrimitive(it)) }
                    },
                )
            }
            val req = Request.Builder()
                .url("${baseUrlProvider()}/mobile/venues/$venueId/kiosk/pack-checkout")
                .conCapacidad()
                .post(json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), payload).toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { res ->
                val body = res.body?.string().orEmpty()
                if (!res.isSuccessful) {
                    val e = rejected(res.code, body)
                    if (res.code == 409 && e.code == "KIOSK_PACK_CHANGED") throw PackChanged(e.message)
                    error("HTTP ${res.code}")
                }
                val root = json.parseToJsonElement(body).jsonObject
                PackCheckout(
                    url = root["url"]?.jsonPrimitive?.contentOrNull ?: error("Sin enlace de pago"),
                    sessionId = root["sessionId"]?.jsonPrimitive?.contentOrNull ?: error("Sin enlace de pago"),
                    expiresAt = root["expiresAt"]?.jsonPrimitive?.contentOrNull,
                )
            }
        }
    }

    /**
     * ¿Ya se pagó? `PAID` sólo cuando las clases ya son suyas (el servidor ya entregó). Con `PAID` el SERVIDOR al día manda
     * además `purchase` (contratos §2); si falta o no se entiende, es null y el pago sigue siendo `PAID`.
     */
    suspend fun packCheckoutStatus(sessionId: String): Result<PackCheckoutStatus> = withContext(Dispatchers.IO) {
        runCatching {
            val venueId = secureStorage.venueId ?: error("No venue")
            val req = Request.Builder()
                .url("${baseUrlProvider()}/mobile/venues/$venueId/kiosk/pack-checkout/$sessionId/status")
                .get()
                .build()
            client.newCall(req).execute().use { res ->
                val body = res.body?.string().orEmpty()
                if (!res.isSuccessful) error("HTTP ${res.code}")
                val root = json.parseToJsonElement(body).jsonObject
                val status = root["status"]?.jsonPrimitive?.contentOrNull
                PackCheckoutStatus(
                    PackStatus.entries.firstOrNull { it.name == status } ?: error("Estado desconocido: $status"),
                    (root["purchase"] as? JsonObject)?.let(::compra),
                )
            }
        }
    }

    private fun objetos(e: JsonElement?): List<JsonObject> = (e as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

    /** Un renglón que sirve para varias manda todas en `covers`; el de una sola, en `product`. */
    private fun tiposDelRenglon(i: JsonObject): List<String?> =
        (i["covers"] as? JsonArray)?.let { c -> objetos(c).map { it.text("type") } } ?: listOf((i["product"] as? JsonObject)?.text("type"))

    /** Un `purchase` incompleto (sin folio o sin monto) no se enseña: null, nunca una falla del pago. */
    private fun compra(p: JsonObject): KioskPurchase? = runCatching {
        KioskPurchase(
            ref = p.text("ref") ?: return null,
            packName = p.text("packName") ?: "Paquete",
            items = objetos(p["items"]).map { i ->
                KioskPurchaseItem(
                    name = i.text("name") ?: "Clases",
                    qty = i.text("qty")?.toIntOrNull() ?: 0,
                    unlimited = (i["unlimited"] as? JsonPrimitive)?.booleanOrNull == true,
                )
            },
            amountPaidCents = p.text("amountPaidCents")?.toLongOrNull() ?: return null,
            currency = p.text("currency") ?: "MXN",
            expiresAt = p.text("expiresAt"),
            daysFromFirstClass = p.text("daysFromFirstClass")?.toIntOrNull(),
            productTypes = (p["productTypes"] as? JsonArray)?.map { (it as? JsonPrimitive)?.contentOrNull },
            purchasedAt = p.text("purchasedAt"),
            venueName = p.text("venueName"),
            timeZone = p.text("timeZone"),
            totalClasses = p.text("totalClasses")?.toIntOrNull(),
            unlimited = (p["unlimited"] as? JsonPrimitive)?.booleanOrNull,
        )
    }.getOrNull()
}

/**
 * La clase del kiosco, tal como la manda el servidor. [closesAt] es el cierre de su ventana en hora del SERVIDOR (texto
 * ISO con `Z`, se devuelve tal cual) y [closesInMs] lo que le quedaba al contestar: con eso el aparato guarda una
 * llegada sin depender de su propio reloj.
 */
data class KioskRosterDto(
    val classTitle: String,
    val startsAt: String,
    val staffFirstName: String?,
    val people: List<KioskPerson>,
    val closesAt: String,
    val closesInMs: Long,
    val arrivedCount: Int? = null,
    val expectedCount: Int? = null,
    /** La clase listada: con ella se piden las páginas siguientes de ESA clase. */
    val classSessionId: String? = null,
)

/** El pago de un paquete, listo para enseñarse como QR. */
data class PackCheckout(val url: String, val sessionId: String, val expiresAt: String?)

/** Lo que dice el servidor del QR: sigue abierto, ya se entregó, o venció. */
enum class PackStatus { OPEN, PAID, EXPIRED }

/** El estado del QR y, con `PAID`, la compra confirmada (contratos §2). */
data class PackCheckoutStatus(val status: PackStatus, val purchase: KioskPurchase? = null)
