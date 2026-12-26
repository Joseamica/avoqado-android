package com.avoqado.pos.reservations.data

import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.reservations.data.model.AddAttendeeRequest
import com.avoqado.pos.reservations.data.model.BulkCreateResult
import com.avoqado.pos.reservations.data.model.ClassSession
import com.avoqado.pos.reservations.data.model.ClassSessionAttendee
import com.avoqado.pos.reservations.data.model.CreateClassSessionBulkRequest
import com.avoqado.pos.reservations.data.model.CreateClassSessionRequest
import com.avoqado.pos.reservations.data.model.UpdateClassSessionRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import com.avoqado.pos.core.data.network.EnvioConLlave
import com.avoqado.pos.core.data.network.RespuestaProhibida
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.data.network.SesionCambiada
import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.core.data.network.conSello
import com.avoqado.pos.core.data.network.leerCancelable
import com.avoqado.pos.core.data.network.nuncaSalio
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

@Singleton
class ClassSessionApi @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
    @Named("apiBaseUrl") private val baseUrlProvider: () -> String,
) {
    private val tag = "🎓Class"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; isLenient = true }
    private val jsonMedia = "application/json".toMediaType()

    private fun base(): String? {
        val venueId = secureStorage.venueId ?: return null
        return "${baseUrlProvider()}/dashboard/venues/$venueId/class-sessions"
    }

    suspend fun list(
        dateFrom: String,
        dateTo: String,
        productId: String? = null,
        status: String? = null,
        background: Boolean = false,
        /** D26: la marca de la carga del Calendario (reservas + clases comparten UN PIN de gerente). */
        rafaga: String? = null,
    ): Result<List<ClassSession>> = call(background, cancelable = true) {
        val params = buildList {
            add("dateFrom=$dateFrom")
            add("dateTo=$dateTo")
            productId?.let { add("productId=$it") }
            status?.let { add("status=$it") }
        }.joinToString("&")
        Request.Builder().url("${base() ?: error("No venue")}?$params").get()
            .apply { if (rafaga != null) header(com.avoqado.pos.core.data.network.ForbiddenInterceptor.RAFAGA_HEADER, rafaga) }
            .build()
    }.mapCatching { json.decodeFromString(ListSerializer(ClassSession.serializer()), it) }

    /** D3 (Codex r9): se corta DE VERDAD al salir del detalle (como el Calendario, D26): su 403 ya no abre el PIN encima de otra pantalla. */
    suspend fun get(sessionId: String, background: Boolean = false): Result<ClassSession> = call(background, cancelable = true) {
        Request.Builder().url("${base() ?: error("No venue")}/$sessionId").get().build()
    }.mapCatching { json.decodeFromString(ClassSession.serializer(), it) }

    suspend fun create(body: CreateClassSessionRequest): Result<ClassSession> = call {
        val payload = json.encodeToString(CreateClassSessionRequest.serializer(), body).toRequestBody(jsonMedia)
        Request.Builder().url(base() ?: error("No venue")).post(payload).build()
    }.mapCatching { json.decodeFromString(ClassSession.serializer(), it) }

    suspend fun createBulk(body: CreateClassSessionBulkRequest): Result<BulkCreateResult> = call {
        val payload = json.encodeToString(CreateClassSessionBulkRequest.serializer(), body).toRequestBody(jsonMedia)
        Request.Builder().url("${base() ?: error("No venue")}/bulk").post(payload).build()
    }.mapCatching { json.decodeFromString(BulkCreateResult.serializer(), it) }

    suspend fun update(sessionId: String, body: UpdateClassSessionRequest): Result<ClassSession> = call {
        val payload = json.encodeToString(UpdateClassSessionRequest.serializer(), body).toRequestBody(jsonMedia)
        Request.Builder().url("${base() ?: error("No venue")}/$sessionId").patch(payload).build()
    }.mapCatching { json.decodeFromString(ClassSession.serializer(), it) }

    /** hz:0e9fdf20:D4: el SERVIDOR puede tardar 32 s en guardarla; con los 30 de siempre se diría «no sabemos» de una que sí quedó. */
    private val clienteQueCancela by lazy { client.newBuilder().readTimeout(35, TimeUnit.SECONDS).build() }

    suspend fun cancel(sessionId: String): Result<ClassSession> = call(cliente = clienteQueCancela) {
        Request.Builder()
            .url("${base() ?: error("No venue")}/$sessionId/cancel")
            .post(ByteArray(0).toRequestBody(jsonMedia))
            .build()
    }.mapCatching { json.decodeFromString(ClassSession.serializer(), it) }.oNoSabemos()

    /** Lo que se mandó y no contestó. Se cambia al quitar a alguien: volver a inscribirla ya es otra inscripción. */
    @Volatile private var altas = altasDeCero()

    /** Una hora y no 10 min: «No se pudo confirmar» puede esperar abierta a que vuelva el internet (el SERVIDOR guarda la llave 24 h). */
    private fun altasDeCero() = EnvioConLlave(client, vigenciaNanos = TimeUnit.HOURS.toNanos(1))

    /**
     * hz:99e19f75:D3: con llave, porque descuenta de su paquete: si la respuesta se pierde, repetir contesta lo que ya se hizo, sin otro lugar ni
     * otro descuento.
     */
    suspend fun addAttendee(sessionId: String, body: AddAttendeeRequest): Result<ClassSessionAttendee> = runCatching {
        val url = "${base() ?: error("No venue")}/$sessionId/attendees"
        val sello = secureStorage.generacion
        val payload = json.encodeToString(AddAttendeeRequest.serializer(), body)
        val r = try {
            altas.post(url, payload, confirma = { leerAsistente(it).isSuccess }) { conSello(sello) }
        } catch (e: SesionCambiada) {
            throw InscripcionSinConfirmar() // entró otra persona a media petición
        }
        when (r) {
            EnvioConLlave.Desenlace.SinConfirmar -> throw InscripcionSinConfirmar()
            is EnvioConLlave.Desenlace.NuncaSalio -> throw java.io.IOException("Sin conexión, intenta de nuevo")
            is EnvioConLlave.Desenlace.Respondio -> {
                val (motivo, codigo) = ServerErrorText.mensajeYCodigo(r.cuerpo)
                if (r.codigo == 409 && motivo != null && codigo in YaSeConto.CODIGOS) throw YaSeConto(motivo, aMano = codigo == YaSeConto.A_MANO)
                leerAsistente(cuerpoOMotivo(r.codigo, r.cuerpo, "POST $url")).getOrThrow()
            }
        }
    }

    private fun leerAsistente(cuerpo: String) = runCatching { json.decodeFromString(ClassSessionAttendee.serializer(), cuerpo) }

    /** [deposit]: qué se hace con lo que ya pagó en línea (hz:0e9fdf20:D4). Sin nada que decidir, va sin cuerpo como siempre. */
    suspend fun removeAttendee(sessionId: String, reservationId: String, deposit: String? = null): Result<Unit> = call {
        Request.Builder().url("${base() ?: error("No venue")}/$sessionId/attendees/$reservationId")
            .run { if (deposit == null) delete() else delete(buildJsonObject { put("deposit", deposit) }.toString().toRequestBody(jsonMedia)) }
            .build()
    }.map { }.oNoSabemos().also { if (it.isSuccess || it.exceptionOrNull() is ClaseSinConfirmar) altas = altasDeCero() }

    /** Lo que no trae una respuesta cierta (se cortó, un 5xx de un intermediario, un 2xx ilegible) pudo quedar: no se afirma nada. */
    private fun <T> Result<T>.oNoSabemos(): Result<T> = recoverCatching { e ->
        throw when {
            e is SesionSinRenovar || e.message == RED_DEL_LOCAL -> e // no llegó, y ya trae su texto
            nuncaSalio(e) -> ClassSessionRepository.OfflineRequiredException()
            e is java.io.IOException || e is SerializationException || (e is NoDelServidor && e.codigo in 500..599) -> ClaseSinConfirmar()
            else -> e
        }
    }

    /**
     * @param background la petición corre SOLA (carga inicial, tick periódico,
     * recarga tras un cambio ajeno). Nadie la pidió, así que su 403 no puede
     * saltar como modal encima de la pantalla en la que esté el usuario.
     */
    private suspend inline fun call(
        background: Boolean = false,
        /**
         * D26: la petición se corta DE VERDAD si se cancela la corrutina (`leerCancelable`, como Informes desde D22). Sólo
         * en las lecturas del Calendario: una carga reemplazada (otra fecha, salir de la pantalla) ya no abre ni sostiene
         * el PIN de gerente. Las escrituras siguen como antes (no se corta un POST a medias).
         */
        cancelable: Boolean = false,
        cliente: OkHttpClient = client,
        crossinline buildRequest: () -> Request,
    ): Result<String> = runCatching {
        val built = buildRequest()
        val req = if (background) {
            built.newBuilder()
                .header(com.avoqado.pos.core.data.network.ForbiddenInterceptor.BACKGROUND_HEADER, "1")
                .build()
        } else {
            built
        }
        val (code, body) = if (cancelable) {
            cliente.leerCancelable(req)
        } else {
            withContext(Dispatchers.IO) {
                cliente.newCall(req).execute().use { it.code to (it.body?.string() ?: "") }
            }
        }
        cuerpoOMotivo(code, body, "${req.method} ${req.url}")
    }

    /** El cuerpo de un 2xx; si no, falla con el motivo que se enseña. */
    private fun cuerpoOMotivo(code: Int, body: String, peticion: String): String =
        if (code in 200..299) {
            body
        } else {
            Log.e(tag, "$peticion -> $code: ${body.take(300)}")
            when (code) {
                // Un 403 que no es nuestro (Cloudflare, el proxy de la red) es la conexión, no el puesto: lo mismo que decide
                // `ForbiddenInterceptor` (D3, Codex r7 #3).
                403 -> if (RespuestaProhibida.esDenegacionPropia(body)) {
                    error("No tienes permiso para esta acción")
                } else {
                    throw java.io.IOException(RED_DEL_LOCAL)
                }
                404 -> error("Sesión no encontrada")
                // 409/422 y demás: el server manda el motivo EXACTO en español
                // ("ya hay una clase a esa hora", "requiere N min de
                // anticipación") — mostrarlo gana sobre un texto genérico.
                else -> throw NoDelServidor(code, apiErrorMessage(code, body))
            }
        }

    /** Con su código: el texto de un 5xx puede ser el del SERVIDOR y ya no decir «HTTP 5…». */
    private class NoDelServidor(val codigo: Int, motivo: String) : IllegalStateException(motivo)

    private companion object {
        const val RED_DEL_LOCAL = "La red del local no dejó pasar la conexión con Avoqado"
    }
}

/** hz:99e19f75:D3: salió y no se sabe si quedó. Repetir es seguro (misma llave). [sinRed]: la repetición no pudo salir, y sigue sin saberse. */
class InscripcionSinConfirmar(sinRed: Boolean = false) : Exception(
    if (sinRed) "Sin conexión. No se sabe si quedó en la clase. Inténtalo otra vez cuando vuelva el internet: no se inscribe ni se descuenta dos veces."
    else "No se sabe si quedó en la clase. Inténtalo otra vez: no se inscribe ni se descuenta dos veces.",
)

/** hz:0e9fdf20:D4: quitar o cancelar salió y no contestó. Van sin llave: no se repiten solas, se relee la clase. */
class ClaseSinConfirmar : Exception("Sin conexión: no sabemos si se guardó. Revisa la clase.")

/**
 * El SERVIDOR no escribió nada: ya tiene lugar en esta clase o, si es [aMano], hace rato alguien le descontó una clase desde su ficha. La pantalla
 * pregunta con [message] y, si es otra, repite con [AddAttendeeRequest.addAnother].
 */
class YaSeConto(override val message: String, val aMano: Boolean) : Exception(message) {
    internal companion object {
        const val A_MANO = "ALREADY_REDEEMED"
        val CODIGOS = setOf("ALREADY_ENROLLED", A_MANO)
    }
}
