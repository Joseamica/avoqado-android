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
     * hz:47a60776:D7: si tocó algo aquí que el SERVIDOR no ha contestado, lo que él diga de su turno puede no contarlo. Se le manda todo junto y la hoja
     * dice cómo quedó con eso; si no contesta (o tarda más de 12 s), lo mismo que sin internet: lo último que supo esta caja, más lo que se tocó
     * en ella. Nunca se acomoda lo de aquí dentro de una respuesta que no se sabe si lo contaba. Todo es de la misma sucursal y de la misma sesión,
     * aunque la hoja ya se haya cerrado y la caja esté en otra.
     */
    suspend fun identifyStaff(pin: String, huella: HuellaDelPin? = null): Result<StaffData> {
        val venueId = secureStorage.venueId ?: return Result.failure(Exception("No venue"))
        val normalizedPin = pin.trim()
        if (!pinRegex.matches(normalizedPin)) {
            return Result.failure(Exception("Ingresa un PIN válido de 4 a 10 dígitos"))
        }
        val epoca = withContext(Dispatchers.IO) { memoria?.epoca() } ?: 0L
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
                    Result.success(recordarla(venueId, normalizedPin, staffData, result, epoca, preguntadoEn))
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
        }
    }

    /**
     * La hoja, con lo que contestó el SERVIDOR a su PIN y lo que contesta a lo que ella tocó aquí ([ColaDeChecadas.alDia]): su turno es el que él leyó
     * después, si ya contaba todos sus toques. Si no los cuenta, el de la caja ([comoLaRecuerda]).
     */
    private suspend fun recordarla(
        venueId: String, pin: String, staff: StaffData, r: StaffIdentifyResponse, epoca: Long, preguntadoEn: Long,
    ): StaffData {
        val firma = r.firma
        if (memoria == null || cola == null || firma == null) return staff
        val turno = if (!staff.clockedIn) null else TurnoRecordado(
            staff.clockInTime.orEmpty(), staff.entryId, staff.llaveEntrada, enDescanso = staff.onBreak, descanso = staff.descanso,
            vigenteHasta = r.currentEntry?.run { if (vigenteHasta == null) SIN_LIMITE else enMs(vigenteHasta) },
        ).run { r.leidoEn?.let { enElRelojDeLaCaja(it, reloj()) } ?: this }
        val conFirma = staff.copy(firma = firma)
        val persona = PersonaRecordada(staff.id, staff.name, staff.role, staff.roleDisplayName, staff.requireClockInPhoto, firma, turno, reloj())
        suspend fun hoja() = cola.deUnaVez {
            val completo = !cola.leFalta(venueId, staff.id)
            val sabe = memoria.recordar(venueId, pin, persona, epoca, preguntadoEn, r.leidoEn, completo)
            if (!completo) return@deUnaVez comoLaRecuerda(venueId, sabe)
            val ahora = cola.turnoAhora(venueId, sabe)
            (if (ahora == turno) conFirma else conFirma.conTurno(ahora)).copy(entradaEnEspera = cola.entradaEnEspera(venueId, staff.id))
        }
        return try {
            withContext(Dispatchers.IO) {
                // Se pregunta antes de leer la hoja: lo que tenía puede acabar de subir en cualquier momento, y entonces hay que leerla otra vez.
                val tenia = cola.tieneAlgo(venueId, staff.id)
                val hoja = hoja()   // antes de esperar a que suba: si cierra la hoja, la caja ya la conoce
                if (!tenia) return@withContext hoja
                cola.alDia(staff.id)
                hoja()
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
        val turno = runCatching { cola!!.turnoAhora(venueId, persona) }.getOrDefault(persona.turno)
        return StaffData(
            id = persona.staffId, name = persona.nombre, role = persona.role, roleDisplayName = persona.roleDisplayName,
            requireClockInPhoto = persona.pideFoto, firma = persona.firma, sinInternet = true,
        ).conTurno(turno?.takeUnless { it.yaAcabo(reloj()) })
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
        /** La del toque: repetirlo porque no hubo respuesta es el mismo. */
        llave: String = java.util.UUID.randomUUID().toString(),
    ): Result<ChecadaRegistrada> {
        val venueId = secureStorage.venueId ?: return Result.failure(Exception("No venue"))
        val fila = staff.firma?.let { firma ->
            ChecadaPendienteEntity(
                llave = llave,
                venueId = venueId,
                staffId = staff.id,
                nombre = staff.name,
                tipo = tipo.name,
                ocurrioAt = reloj(),
                firma = firma,
                // Los de un descanso son sólo para la hoja: el SERVIDOR lo acomoda por su hora, y no espera a su Entrada.
                timeEntryId = staff.entryId.takeIf { tipo != TipoDeChecada.ENTRADA },
                llaveEntrada = staff.llaveEntrada.takeIf { staff.entryId == null && (tipo == TipoDeChecada.SALIDA || tipo == TipoDeChecada.INICIO_DESCANSO) },
                descanso = staff.descanso.takeIf { tipo == TipoDeChecada.FIN_DESCANSO },
                nota = nota?.take(NOTA_MAXIMA),
                foto = foto,
            )
        }
        if (cola != null && fila != null) {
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
            TipoDeChecada.INICIO_DESCANSO -> startBreak(pin, huella, llave).map { ChecadaRegistrada() }
            TipoDeChecada.FIN_DESCANSO -> endBreak(pin, nota, huella).map { ChecadaRegistrada() }
        }.onSuccess {
            // No quedó en la fila y esta ruta no dice cómo quedó: si se va el internet, la caja ya sabe que está (o no) en descanso.
            if (tipo.esDeDescanso && fila != null) withContext(Dispatchers.IO) { memoria?.cambiarTurno(venueId, staff.id) { it.tras(fila) } }
        }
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
    suspend fun startBreak(pin: String, huella: HuellaDelPin? = null, llave: String? = null): Result<Unit> =
        postTimeAction("break/start", pin, huella = huella, llave = llave).map { }
    suspend fun endBreak(pin: String, note: String? = null, huella: HuellaDelPin? = null): Result<Unit> =
        postTimeAction("break/end", pin, note = note, huella = huella).map { }

    private suspend fun postTimeAction(
        action: String,
        pin: String,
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
internal const val ESPERA_30_SEGUNDOS = "Sin conexión. Espera 30 segundos y vuelve a intentar."

/** La del SERVIDOR (`checadorDelPos.schema.ts`). */
private const val NOTA_MAXIMA = 500

private fun StaffData.conTurno(t: TurnoRecordado?) = copy(
    clockedIn = t != null, onBreak = t?.enDescanso == true, clockInTime = t?.clockInTime, entryId = t?.timeEntryId, llaveEntrada = t?.llaveEntrada,
    descanso = t?.descanso, lastEntry = null,
)

/** Nadie marcó su salida y ya no es su turno: sin internet la caja ofrece «Entrada». Cuándo lo dice el SERVIDOR; si no lo ha dicho, [turnoAcabado]. */
internal fun TurnoRecordado.yaAcabo(ahora: Long) = vigenteHasta?.let { ahora >= it } ?: turnoAcabado(clockInTime, java.time.Instant.ofEpochMilli(ahora))

/**
 * La regla de fábrica con que el SERVIDOR cierra las salidas olvidadas: a las 4:00 del día siguiente, con 12 h por lo menos. Para una Entrada que
 * él todavía no conoce: el corte de la sucursal y el horario de la persona sólo los sabe él.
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
