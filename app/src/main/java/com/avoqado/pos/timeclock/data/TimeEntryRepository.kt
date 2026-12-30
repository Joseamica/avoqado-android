package com.avoqado.pos.timeclock.data

import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.RendirseRapido
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.dactilar.DedoAPin
import com.avoqado.pos.dactilar.HuellaDelPin
import com.avoqado.pos.timeclock.data.model.StaffData
import com.avoqado.pos.timeclock.data.model.StaffIdentifyRequest
import com.avoqado.pos.timeclock.data.model.StaffIdentifyResponse
import com.avoqado.pos.timeclock.data.model.toStaffDataOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TimeEntryRepository @Inject constructor(
    private val secureStorage: SecureStorage,
    client: OkHttpClient,
    /** Lo que hace que el reloj funcione sin internet (hz:45c542ef:D4). Sin ellos (las pruebas de antes), pide internet como siempre. */
    private val memoria: MemoriaDelChecador? = null,
    private val cola: ColaDeChecadas? = null,
) {
    // Los cuerpos del checador contienen PIN y no deben registrarse.
    private val client = client.newBuilder()
        .apply { interceptors().removeAll { com.avoqado.pos.core.di.esRegistroDeRed(it) } }
        .build()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val pinRegex = Regex("^\\d{4,10}$")
    internal var reloj: () -> Long = System::currentTimeMillis

    /** La sucursal de la sesión: la del dedo en el teclado del checador (hz:45c542ef:D1). */
    val venueId: String? get() = secureStorage.venueId

    /**
     * [huella]: el PIN viene de la cajita y sólo vale como esa persona (hz:45c542ef:D1). Sin ella, el cuerpo es el de siempre.
     *
     * hz:45c542ef:D4: si nadie contesta (o el SERVIDOR truena), la reconoce la memoria de esta caja ([StaffData.sinInternet]), con el turno
     * como lo dejó la última vez. Quien nunca se ha identificado aquí con internet no puede: sale [SinRespuesta] y lo dice.
     *
     * hz:5930cb52:D2: si tenía algo por subir, primero sube y luego se pregunta otra vez, con su fila detenida. Si no, lo que contesta el SERVIDOR
     * y lo que sigue en la fila hablan de momentos distintos, y la hoja decía «Trabajando» a quien ya había salido. Si nadie contesta, o tarda más
     * de 12 s, vale lo que ya sabe la caja: lo que contestó la primera vez, más lo que alcanzó a subir. Las dos preguntas son de la misma sucursal
     * y de la misma sesión, aunque la hoja ya se haya cerrado y la caja esté en otra.
     */
    suspend fun identifyStaff(pin: String, huella: HuellaDelPin? = null): Result<StaffData> {
        val venueId = secureStorage.venueId ?: return Result.failure(Exception("No venue"))
        val normalizedPin = pin.trim()
        if (!pinRegex.matches(normalizedPin)) {
            return Result.failure(Exception("Ingresa un PIN válido de 4 a 10 dígitos"))
        }
        val epoca = withContext(Dispatchers.IO) { memoria?.epoca() } ?: 0L
        val conPendientes = cola?.conPendientes().orEmpty()
        val r = preguntar(venueId, normalizedPin, huella, epoca)
        val quien = r.getOrNull()?.takeIf { !it.sinInternet && it.firma != null && it.id in conPendientes } ?: return r
        val despues = cola?.trasSubirLoDe(quien.id) { preguntar(venueId, normalizedPin, huella, epoca) }
        if (despues != null && despues.exceptionOrNull() !is SinRespuesta && despues.getOrNull()?.sinInternet != true) return despues
        // Por quién es y no por su PIN: ya se sabe. Si la caja no pudo guardarla, queda lo que contestó la primera vez.
        return cola?.deUnaVez { withContext(Dispatchers.IO) { memoria?.de(venueId, quien.id) }?.let { Result.success(comoLaRecuerda(venueId, it)) } } ?: r
    }

    private suspend fun preguntar(venueId: String, normalizedPin: String, huella: HuellaDelPin?, epoca: Long): Result<StaffData> {
        val preguntadoEn = memoria?.momento() ?: 0L
        return try {
            val body = json.encodeToString(StaffIdentifyRequest.serializer(), StaffIdentifyRequest(normalizedPin, huella?.paraStaffVenueId, huella?.huellaRevision))
                .toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/venues/$venueId/time-clock/identify")
                .header(RendirseRapido.HEADER, "1")
                .post(body)
                .build()

            val (responseCode, responseBody) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

            if (responseCode in 200..299) {
                val result = json.decodeFromString<StaffIdentifyResponse>(responseBody)
                val staffData = result.toStaffDataOrNull()
                if (staffData != null) {
                    Result.success(recordarla(venueId, normalizedPin, staffData, result.firma, epoca, preguntadoEn))
                } else {
                    Result.failure(Exception(result.message ?: "No se pudo identificar al usuario"))
                }
            } else {
                val rechazo = ErrorDelServidor(parseErrorMessage(responseBody, "PIN incorrecto"), parseErrorCode(responseBody), responseCode)
                if (responseCode == 401 || rechazo.code == DedoAPin.HUELLA_PIN_VIEJO) {
                    withContext(Dispatchers.IO) { memoria?.olvidar(venueId, normalizedPin, preguntadoEn) }
                }
                if (responseCode >= 500) deLaMemoria(venueId, normalizedPin) ?: Result.failure(rechazo) else Result.failure(rechazo)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Sin respuesta, o contestó algo que no es Avoqado (el portal del WiFi).
            Log.w("⏰", "Identificar sin respuesta: ${e.javaClass.simpleName}")
            deLaMemoria(venueId, normalizedPin) ?: Result.failure(SinRespuesta(humanNetworkMessage(e)))
        } finally {
            memoria?.contesto(preguntadoEn)
        }
    }

    /** La caja se queda con lo que dijo el SERVIDOR, y la hoja ve además lo que esa persona checó aquí y él todavía no contesta. */
    private suspend fun recordarla(venueId: String, pin: String, staff: StaffData, firma: String?, epoca: Long, preguntadoEn: Long): StaffData {
        if (memoria == null || cola == null || firma == null) return staff
        val turno = if (staff.clockedIn) TurnoRecordado(staff.clockInTime.orEmpty(), staff.entryId, staff.llaveEntrada, enDescanso = staff.onBreak, descanso = staff.descanso) else null
        val conFirma = staff.copy(firma = firma)
        return try {
            withContext(Dispatchers.IO) {
                cola.deUnaVez {
                    val sabe = memoria.recordar(
                        venueId, pin,
                        PersonaRecordada(staff.id, staff.name, staff.role, staff.roleDisplayName, staff.requireClockInPhoto, firma, turno, reloj()),
                        epoca, preguntadoEn, yaTermino = staff.lastEntry?.llaveEntrada,
                    )
                    staff.lastEntry?.let { e -> e.llaveEntrada?.let { cola.yaAcabo(it, e.id.orEmpty()) } }
                    val ahora = cola.turnoAhora(venueId, staff.id, sabe)
                    if (ahora == turno) conFirma else conFirma.conTurno(ahora)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("⏰", "No se pudo leer la fila de checadas: ${e.javaClass.simpleName}")
            conFirma
        }
    }

    /** Quien tiene ese PIN según esta caja. null: esta caja no tiene memoria. */
    private suspend fun deLaMemoria(venueId: String, pin: String): Result<StaffData>? {
        if (cola == null || memoria == null) return null
        return cola.deUnaVez {
            when (val r = withContext(Dispatchers.IO) { memoria.buscar(venueId, pin) }) {
                is Reconocido.Es -> Result.success(comoLaRecuerda(venueId, r.quien))
                Reconocido.NoLoConoce -> Result.failure(SinRespuesta(NO_TE_CONOCE_SIN_INTERNET))
                is Reconocido.Espera -> Result.failure(SinRespuesta(ESPERA_30_SEGUNDOS))
            }
        }
    }

    /**
     * Lo que sabe la caja de [persona], sin preguntarle a nadie: el turno que recuerda y lo que ella checó aquí y sigue por subir. Se llama dentro del
     * mismo [ColaDeChecadas.deUnaVez] en que se leyó a [persona].
     */
    private suspend fun comoLaRecuerda(venueId: String, persona: PersonaRecordada): StaffData {
        val turno = runCatching { cola!!.turnoAhora(venueId, persona.staffId, persona.turno) }.getOrDefault(persona.turno)
        return StaffData(
            id = persona.staffId, name = persona.nombre, role = persona.role, roleDisplayName = persona.roleDisplayName,
            requireClockInPhoto = persona.pideFoto, firma = persona.firma, sinInternet = true,
        ).conTurno(turno?.takeUnless { turnoAcabado(it.clockInTime, java.time.Instant.ofEpochMilli(reloj())) })
    }

    /**
     * Una checada de [staff] (hz:45c542ef:D4). Con su firma se guarda en la caja ANTES de salir y, si no hay internet, sube sola después. Sin
     * firma (SERVIDOR viejo, aparato sin registrar) o si el disco no deja guardar, va por las rutas de siempre, que piden internet.
     */
    suspend fun checar(
        staff: StaffData,
        tipo: TipoDeChecada,
        pin: String,
        huella: HuellaDelPin? = null,
        nota: String? = null,
        foto: ByteArray? = null,
    ): Result<ChecadaRegistrada> {
        val venueId = secureStorage.venueId ?: return Result.failure(Exception("No venue"))
        if (cola != null && staff.firma != null) {
            val deSuTurno = tipo != TipoDeChecada.ENTRADA
            val fila = ChecadaPendienteEntity(
                llave = java.util.UUID.randomUUID().toString(),
                venueId = venueId,
                staffId = staff.id,
                nombre = staff.name,
                tipo = tipo.name,
                ocurrioAt = reloj(),
                firma = staff.firma,
                timeEntryId = staff.entryId.takeIf { deSuTurno },
                llaveEntrada = staff.llaveEntrada.takeIf { deSuTurno && staff.entryId == null },
                descanso = staff.descanso.takeIf { tipo == TipoDeChecada.FIN_DESCANSO },
                nota = nota?.take(NOTA_MAXIMA),
                foto = foto,
            )
            try {
                return cola.checar(fila)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("⏰", "La checada no se pudo guardar en la caja (${e.javaClass.simpleName}): va directo al SERVIDOR")
            }
        }
        return when (tipo) {
            TipoDeChecada.ENTRADA -> clockInConSelfie(pin, nota, foto, huella).map { ChecadaRegistrada(fotoGuardada = it) }
            TipoDeChecada.SALIDA -> clockOut(pin, nota, huella, staff.entryId).map { ChecadaRegistrada(horas = it) }
            TipoDeChecada.FIN_DESCANSO -> endBreak(pin, nota, huella).map { ChecadaRegistrada() }
        }
    }

    /**
     * Iniciar un descanso: lo único del reloj que pide internet (founder, 26-dic: workspace
     * `docs/audit/2026-12-25-checador-y-relevo-sin-red/direccion.md`). Así, cuando un regreso guardado sube tarde, el SERVIDOR ya sabe de qué
     * descanso es. Antes sube lo que esa persona tenía guardado: sin su entrada o su regreso, el SERVIDOR no la ve trabajando.
     */
    suspend fun iniciarDescanso(
        staff: StaffData,
        pin: String,
        breakType: String?,
        huella: HuellaDelPin? = null,
        /** La del toque: si se repite porque no hubo respuesta, el SERVIDOR sabe que es el mismo. */
        llave: String? = null,
    ): Result<ChecadaRegistrada> {
        if (staff.firma != null && cola?.alDia(staff.id) == false) return Result.failure(PideInternet())
        // Antes de salir: si se pierde la respuesta, «Terminar descanso» lo nombra con esta llave (Codex c8 #1).
        llave?.let { recordarTurno(staff.id) { turno -> turno?.copy(descanso = it) } }
        return startBreak(pin, breakType, huella, llave).map { turno ->
            // Si se va el internet, esta caja ya sabe que está en descanso y le ofrece terminarlo. El turno es el que dice el SERVIDOR: pudo
            // salir y volver a entrar en otro aparato con esta hoja abierta (Codex c5 #4).
            recordarTurno(staff.id) { turno ?: it }
            ChecadaRegistrada()
        }
    }

    private suspend fun recordarTurno(staffId: String, cambio: (TurnoRecordado?) -> TurnoRecordado?) {
        val venueId = secureStorage.venueId ?: return
        withContext(Dispatchers.IO) { memoria?.cambiarTurno(venueId, staffId, cambio) }
    }

    /** La hoja ya le dijo a la persona por qué no se registró: no se queda en la fila ([ErrorDelServidor.llave]). */
    suspend fun olvidarChecada(llave: String) {
        runCatching { cola?.quitar(llave) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }

    suspend fun clockIn(pin: String, note: String? = null, huella: HuellaDelPin? = null): Result<Unit> =
        postTimeAction("clock-in", pin, note = note, huella = huella).map { }

    /**
     * Marca Entrada con la foto de entrada (JPEG) cuando el negocio la pide: viaja en base64 en la misma petición y el
     * servidor la guarda en su almacén privado. Por este camino (quien no trae firma) no hay checada sin red y la foto no
     * se guarda en el aparato; con firma va por [checar], que guarda las dos.
     *
     * Devuelve si el servidor de verdad GUARDÓ la foto: si su almacén falla, registra la entrada sin ella, y el acuse no
     * puede decir «con tu foto» (visto en el banco del encargo b0c1a1).
     */
    suspend fun clockInConSelfie(pin: String, note: String?, selfieJpeg: ByteArray?, huella: HuellaDelPin? = null): Result<Boolean> =
        postTimeAction("clock-in", pin, note = note, selfieJpeg = selfieJpeg, huella = huella).map { body ->
            selfieJpeg != null && fotoGuardada(body)
        }
    /**
     * La Salida. [timeEntryId]: el turno que la hoja enseña (W2, hz:45c542ef:D1); si ya no es el abierto, el SERVIDOR no cierra nada y
     * contesta 409 `TURNO_YA_CERRADO`. Sin él, cierra el abierto como siempre. Devuelve las horas netas del SERVIDOR (null si no vienen).
     */
    suspend fun clockOut(pin: String, note: String? = null, huella: HuellaDelPin? = null, timeEntryId: String? = null): Result<Double?> =
        postTimeAction("clock-out", pin, note = note, huella = huella, timeEntryId = timeEntryId).map { horasDeLaSalida(it) }
    /** Devuelve el turno, ya en descanso (null si no viene). */
    suspend fun startBreak(pin: String, breakType: String? = null, huella: HuellaDelPin? = null, llave: String? = null): Result<TurnoRecordado?> =
        postTimeAction("break/start", pin, breakType, huella = huella, llave = llave).map { turnoEnDescanso(it) }
    suspend fun endBreak(pin: String, note: String? = null, huella: HuellaDelPin? = null): Result<Unit> =
        postTimeAction("break/end", pin, note = note, huella = huella).map { }

    private suspend fun postTimeAction(
        action: String,
        pin: String,
        breakType: String? = null,
        note: String? = null,
        selfieJpeg: ByteArray? = null,
        huella: HuellaDelPin? = null,
        timeEntryId: String? = null,
        llave: String? = null,
    ): Result<String> {
        val venueId = secureStorage.venueId ?: return Result.failure(Exception("No venue"))
        val normalizedPin = pin.trim()

        if (!pinRegex.matches(normalizedPin)) {
            return Result.failure(Exception("Ingresa un PIN válido de 4 a 10 dígitos"))
        }

        return try {
            val bodyJson = buildJsonObject {
                put("pin", normalizedPin)
                if (huella != null) {
                    put("paraStaffVenueId", huella.paraStaffVenueId)
                    put("huellaRevision", huella.huellaRevision)
                }
                if (breakType != null) put("breakType", breakType)
                if (note != null) put("note", note)
                if (selfieJpeg != null) put("checkInPhoto", java.util.Base64.getEncoder().encodeToString(selfieJpeg))
                if (timeEntryId != null) put("timeEntryId", timeEntryId)
                if (llave != null) put("llave", llave)
            }.toString()
            val body = bodyJson.toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/venues/$venueId/time-clock/$action")
                .post(body)
                .build()

            val (responseCode, responseBody) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }
            if (responseCode in 200..299) {
                Log.d("⏰", "✅ Time clock action: $action")
                Result.success(responseBody)
            } else {
                Result.failure(
                    ErrorDelServidor(
                        parseErrorMessage(responseBody, "Error en acción: $action"), parseErrorCode(responseBody), responseCode,
                        parseClockOutTime(responseBody),
                    ),
                )
            }
        } catch (e: Exception) {
            Log.e("⏰", "Time clock error: ${e.message}")
            Result.failure(SinRespuesta(humanNetworkMessage(e)))
        }
    }
}

/**
 * Traduce el fallo de red al idioma del empleado.
 *
 * Antes se le enseñaba la excepción cruda —"Failed to connect to
 * /10.55.2.158:3000"— a quien sólo quiere marcar su entrada: no entiende qué
 * pasó, no sabe si quedó registrado, y no tiene idea de qué hacer. Sólo sale a
 * quien este aparato no recuerda (o sin firma): los demás checan sin internet ([checar]).
 */
private fun humanNetworkMessage(e: Exception): String = when (e) {
    is java.net.UnknownHostException,
    is java.net.ConnectException,
    is java.net.SocketTimeoutException,
    is java.io.IOException,
    ->
        "Sin conexión. El reloj necesita internet para registrar tu turno; " +
            "revisa la red e inténtalo de nuevo."
    else -> e.message?.takeIf { it.isNotBlank() && !it.contains("Failed to connect", ignoreCase = true) }
        ?: "No se pudo completar la acción. Inténtalo de nuevo."
}

/** Quien nunca se identificó en esta caja con internet (hz:45c542ef:D4). */
internal const val NO_TE_CONOCE_SIN_INTERNET = "Sin conexión. Este aparato todavía no conoce tu PIN: la primera vez necesita internet."
internal const val DESCANSO_PIDE_INTERNET = "Sin conexión: para iniciar tu descanso se necesita internet."
internal const val ESPERA_30_SEGUNDOS = "Sin conexión. Espera 30 segundos y vuelve a intentar."

/** La del SERVIDOR (`checadorDelPos.schema.ts`). */
private const val NOTA_MAXIMA = 500

private fun StaffData.conTurno(t: TurnoRecordado?) = copy(
    clockedIn = t != null, onBreak = t?.enDescanso == true, clockInTime = t?.clockInTime, entryId = t?.timeEntryId, llaveEntrada = t?.llaveEntrada,
    descanso = t?.descanso, lastEntry = null,
)

/**
 * Un turno que nadie cerró se da por acabado a las 4:00 del día siguiente, con 12 h por lo menos: es la regla con que el SERVIDOR cierra las
 * salidas olvidadas. Sin internet la caja la aplica sola, para ofrecer «Entrada» a quien ayer no marcó su salida.
 */
internal fun turnoAcabado(clockInTime: String, ahora: java.time.Instant): Boolean {
    val entrada = runCatching { java.time.Instant.parse(clockInTime) }.getOrNull() ?: return false
    val local = VenueTimeZone.at(entrada).toLocalDateTime()
    val corte = local.toLocalDate().atTime(4, 0).let { if (it.isAfter(local)) it else it.plusDays(1) }
    return ahora >= maxOf(VenueTimeZone.fromLocalDateTime(corte).toInstant(), entrada.plusSeconds(12 * 3_600))
}

/** `{"timeEntry":{"totalHours":"7.5"}}` (texto o número) → 7.5. Cualquier otra forma → null. */
internal fun horasDeLaSalida(body: String): Double? = runCatching {
    (timeClockErrorJson.parseToJsonElement(body).jsonObject["timeEntry"]?.jsonObject?.get("totalHours") as? kotlinx.serialization.json.JsonPrimitive)
        ?.content?.toDoubleOrNull()
}.getOrNull()

/** `{"timeEntry":{"id":"…","clockInTime":"…","activeBreak":{"id":"…"}}}`; cualquier otra forma → null. */
private fun turnoEnDescanso(body: String): TurnoRecordado? = runCatching {
    val turno = timeClockErrorJson.parseToJsonElement(body).jsonObject.getValue("timeEntry").jsonObject
    fun kotlinx.serialization.json.JsonObject.texto(k: String) = (getValue(k) as kotlinx.serialization.json.JsonPrimitive).content
    TurnoRecordado(turno.texto("clockInTime"), turno.texto("id"), enDescanso = true, descanso = turno.getValue("activeBreak").jsonObject.texto("id"))
}.getOrNull()

/** `{"timeEntry":{"checkInPhotoUrl":"private/…"}}` → true. Cualquier otra forma (o null) → false. */
internal fun fotoGuardada(body: String): Boolean = runCatching {
    val entrada = timeClockErrorJson.parseToJsonElement(body).jsonObject["timeEntry"]?.jsonObject
    val foto = entrada?.get("checkInPhotoUrl")
    foto is kotlinx.serialization.json.JsonPrimitive && foto.isString && foto.content.isNotBlank()
}.getOrDefault(false)

/**
 * El rechazo del SERVIDOR al checador: su `message` tal cual y su `code` si trae uno (hz:45c542ef:D1: `HUELLA_PIN_VIEJO`).
 * Es una `Exception` como siempre; quien no mira el `code` no nota nada. [status]: el HTTP de la respuesta (el checador relee ante un 400
 * sin `code`, T2). [clockOutTime]: en un 409 `TURNO_YA_CERRADO`, cuándo se cerró ese turno (ISO; campo opcional del SERVIDOR, W3').
 */
class ErrorDelServidor(
    message: String,
    val code: String? = null,
    val status: Int? = null,
    val clockOutTime: String? = null,
    /** La checada que rechazó, si estaba guardada en la caja: quien la tiene enfrente la quita ([ColaDeChecadas.quitar]). */
    val llave: String? = null,
) : Exception(message)

/** La petición del checador salió (o pudo salir) y no hubo respuesta: el SERVIDOR pudo haberla registrado. La hoja dice el aviso y no relee (W9, hz:45c542ef:D1): el siguiente toque trae su 400/409. */
class SinRespuesta(message: String) : Exception(message)

/** Iniciar un descanso necesita internet y no hay: no salió nada, no hay qué confirmar. */
class PideInternet : Exception(DESCANSO_PIDE_INTERNET)

@Serializable
private data class TimeClockErrorResponse(
    val message: String? = null,
    val code: String? = null,
)

private val timeClockErrorJson = Json { ignoreUnknownKeys = true }

private fun parseErrorCode(responseBody: String): String? {
    if (responseBody.isBlank()) return null
    return runCatching { timeClockErrorJson.decodeFromString<TimeClockErrorResponse>(responseBody).code?.takeIf { it.isNotBlank() } }.getOrNull()
}

/** `clockOutTime` del rechazo, arriba o en `details` (como lo arme el SERVIDOR). */
private fun parseClockOutTime(responseBody: String): String? = runCatching {
    val cuerpo = timeClockErrorJson.parseToJsonElement(responseBody).jsonObject
    val campo = cuerpo["clockOutTime"] ?: (cuerpo["details"] as? kotlinx.serialization.json.JsonObject)?.get("clockOutTime")
    (campo as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
}.getOrNull()

private fun parseErrorMessage(responseBody: String, fallback: String): String {
    if (responseBody.isBlank()) return fallback

    return runCatching {
        timeClockErrorJson
            .decodeFromString<TimeClockErrorResponse>(responseBody)
            .message
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: fallback
    }.getOrDefault(fallback)
}
