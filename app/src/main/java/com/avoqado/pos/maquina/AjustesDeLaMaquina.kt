package com.avoqado.pos.maquina

import android.content.Context
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.ServerErrorText
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

// MARK: - Textos de la hoja «Máquina de efectivo» (C6)

const val TEXTO_IP_INVALIDA = "Escribe la IP como 192.168.1.50"
const val TEXTO_PENDIENTES_DE_LA_MAQUINA = "Hay cobros de la máquina sin subir o en duda: resuélvelos primero"
/** R5#10: lo mismo dice la fila apagada en Ajustes y el 403 del SERVIDOR. Sin PIN de gerente en la acción: se entra con el suyo. */
const val TEXTO_SIN_PERMISO = "Pide a un gerente que entre con su PIN (cambio de usuario) para configurar la máquina"
const val TEXTO_SIN_RED_EMPAREJAR = "Se necesita internet para emparejar"
const val TEXTO_SIN_RED_DESEMPAREJAR = "Se necesita internet para desemparejar"
/** Recorte R1 (21-nov): el SERVIDOR no empareja otra PC (ni apaga ésta) mientras el negocio tenga cobros de la máquina a medias (409). */
const val TEXTO_FOLIOS_SIN_TERMINAR = "Hay cobros de la máquina sin terminar: termínalos en el panel antes de emparejar otra PC"
const val TEXTO_FOLIOS_SIN_TERMINAR_AL_DESEMPAREJAR = "Hay cobros de la máquina sin terminar: termínalos en el panel antes de desemparejar esta PC"

/**
 * La IP de la máquina como la acepta el SERVIDOR (`z.ip({ version: 'v4' })`): cuatro números de 0 a 255 con dígitos ASCII.
 * Un cero a la izquierda («01») se rechaza aunque el SERVIDOR lo aceptara: no se sabe si alguien quiso escribir octal.
 */
fun esIpv4(texto: String): Boolean {
    val partes = texto.trim().split('.')
    return partes.size == 4 && partes.all { p ->
        p.length in 1..3 && p.all { it in '0'..'9' } && !(p.length > 1 && p[0] == '0') && p.toInt() <= 255
    }
}

/** Lo que ESTA PC recuerda de su máquina. En WINDOWS vive en la carpeta de datos (`shared_prefs/`). */
@Singleton
class MaquinaDeEfectivoPrefs @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences(NOMBRE, Context.MODE_PRIVATE)

    val ip: String? get() = prefs.getString(IP, null)

    /** Emparejada con el SERVIDOR (R4-3). La credencial vive aparte, en [BovedaDeLaMaquina]. */
    val activa: Boolean get() = prefs.getBoolean(ACTIVA, false)

    /** Codex código r1 #10: la sucursal con la que se emparejó. La máquina sólo cobra con la sesión en ESA sucursal. */
    val venueId: String? get() = prefs.getString(SUCURSAL, null)

    /** Su nombre, para decir «Esta PC está emparejada con <sucursal>» desde otra. */
    val nombreDeLaSucursal: String? get() = prefs.getString(NOMBRE_DE_LA_SUCURSAL, null)

    /** Rediseño del SERVIDOR (r6-6): el emparejamiento que entregó el alta; cada cobro lo congela al empezar. */
    val bindingId: String? get() = prefs.getString(EMPAREJAMIENTO, null)

    /** r3 #7: el aparato de ESTA PC para el SERVIDOR (`deviceId` de sus acuses); lo dice el primer acuse de un POST de esta PC. */
    val dispositivo: String? get() = prefs.getString(DISPOSITIVO, null)

    fun guardar(
        ip: String?,
        activa: Boolean,
        venueId: String? = this.venueId,
        nombreDeLaSucursal: String? = this.nombreDeLaSucursal,
        bindingId: String? = this.bindingId,
    ) {
        check(
            prefs.edit().putString(IP, ip).putBoolean(ACTIVA, activa).putString(SUCURSAL, venueId)
                .putString(NOMBRE_DE_LA_SUCURSAL, nombreDeLaSucursal).putString(EMPAREJAMIENTO, bindingId)
                // Otra sucursal es otro aparato para el SERVIDOR: se vuelve a aprender.
                .apply { if (venueId != this@MaquinaDeEfectivoPrefs.venueId) putString(DISPOSITIVO, null) }
                .commit(),
        ) { "No se pudo guardar el ajuste de la máquina" }
    }

    fun recordarDispositivo(deviceId: String) {
        if (deviceId != dispositivo) prefs.edit().putString(DISPOSITIVO, deviceId).commit()
    }

    /**
     * r3 #7 y Codex código r3 #10: ¿el `deviceId` que el SERVIDOR dice dueño de un folio es ESTA PC? Sólo si ya se aprendió (de un POST
     * con su credencial): un acuse que no lo dice, o que dice otro, nunca retira nada de esta PC.
     */
    fun esDeEstaPc(deviceId: String?): Boolean = deviceId != null && deviceId == dispositivo

    /** Codex código r1 #10: emparejada, y con la sesión en la MISMA sucursal del emparejamiento. */
    fun activaEn(venueIdDeLaSesion: String?): Boolean = activa && venueId != null && venueId == venueIdDeLaSesion

    companion object {
        const val NOMBRE = "avoqado_maquina_efectivo"
        private const val IP = "ip"
        private const val ACTIVA = "activa"
        private const val SUCURSAL = "sucursal"
        private const val NOMBRE_DE_LA_SUCURSAL = "sucursal_nombre"
        private const val EMPAREJAMIENTO = "binding_id"
        private const val DISPOSITIVO = "device_id"
    }
}

/**
 * La credencial que el SERVIDOR entrega UNA vez al emparejar (R5#3) y que viaja en `X-Cash-Machine-Credential`. En WINDOWS se
 * cifra con DPAPI de MÁQUINA (`desktop/`, `MaquinaModule`): una copia del perfil en otra PC no la abre y [leer] da null.
 */
interface BovedaDeLaMaquina {
    fun guardar(credencial: String)
    /** null = no hay, o esta PC no la puede descifrar (perfil copiado de otra). */
    fun leer(): String?
    fun borrar()
}

/**
 * «Probar conexión»: true si en [plazoMs] llega el `sockets` de la máquina. Abre su PROPIA conexión y la cierra al terminar;
 * [okHttp] debe ser uno sin los interceptores de la API (no se le manda la sesión a un aparato de la red local).
 */
suspend fun probarConexion(ip: String, okHttp: OkHttpClient, puerto: Int = 8080, plazoMs: Long = 5_000): Boolean = coroutineScope {
    val cliente = ClienteDeLaMaquina(okHttp, this, System::currentTimeMillis)
    // Se suscribe ANTES de conectar: `recibidos` no repite lo que ya pasó.
    val sockets = async(start = CoroutineStart.UNDISPATCHED) { cliente.recibidos.first { it.mensaje is MensajeDeLaMaquina.Sockets } }
    try {
        cliente.conectar(ip, puerto)
        withTimeoutOrNull(plazoMs) { sockets.await() } != null
    } finally {
        cliente.desconectar()
        sockets.cancel()
    }
}

/**
 * Lo que deja un emparejamiento: la credencial (DPAPI), la sucursal en que vale (Codex código r1 #10), el `bindingId` que congela cada
 * cobro (r6-6) y las máquinas cuya PC anterior quedó dada de baja ([reemplazadas], sus IP): hay que desconectarlas de la máquina.
 */
data class Emparejado(
    val credencial: String,
    val venueId: String,
    val nombreDeLaSucursal: String?,
    val bindingId: String? = null,
    val reemplazadas: List<String> = emptyList(),
)

/** «Se dio de baja la PC anterior (<ip>): desconéctala de la máquina» (la QuickPay acepta comandos de quien sea). */
fun textoDePcReemplazada(ips: List<String>): String? =
    ips.distinct().takeIf { it.isNotEmpty() }?.let { "Se dio de baja la PC anterior (${it.joinToString(", ")}): desconéctala de la máquina" }

/**
 * `POST|DELETE /mobile/venues/:venueId/cash-machine/binding` (R4-3). ONLINE-ONLY a propósito: el SERVIDOR revoca y entrega la
 * credencial; nada se encola. El `X-Device-ID` lo pone `DeviceHeadersInterceptor` en el cliente de la app. Una falla de red
 * llega como [IOException]; cualquier otra, con el texto para la hoja.
 */
@Singleton
class EmparejamientoDeLaMaquina @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
) {
    /** Seam de pruebas: apuntar a un MockWebServer. */
    internal var baseUrl: String = ApiConstants.BASE_URL

    /** La sucursal de la sesión (con la que se empareja, Codex código r1 #10). */
    val sucursalDeLaSesion: String? get() = secureStorage.venueId

    /** La credencial (sale sólo aquí; nunca a la bitácora) y la sucursal en que se emparejó (Codex código r1 #10). */
    suspend fun emparejar(machineIp: String): Result<Emparejado> {
        val venueId = secureStorage.venueId
        val nombre = secureStorage.venueName
        return llamar(Request.Builder().post(JSONObject().put("machineIp", machineIp).toString().toRequestBody(JSON)), TEXTO_FOLIOS_SIN_TERMINAR) { cuerpo ->
            val json = JSONObject(cuerpo)
            val credencial = json.optString("credential").takeIf { it.isNotBlank() } ?: error("El servidor no mandó la credencial")
            val reemplazadas = json.optJSONArray("replaced")?.let { r -> (0 until r.length()).mapNotNull { r.optJSONObject(it)?.optString("machineIp") } }
            Emparejado(
                credencial, requireNotNull(venueId), nombre,
                bindingId = json.optString("bindingId").takeIf { !json.isNull("bindingId") && it.isNotBlank() },
                reemplazadas = reemplazadas.orEmpty().filter { it.isNotBlank() },
            )
        }
    }

    suspend fun desemparejar(): Result<Unit> = llamar(Request.Builder().delete(), TEXTO_FOLIOS_SIN_TERMINAR_AL_DESEMPAREJAR) {}

    /** [conFoliosAMedias]: lo que dice la hoja si el SERVIDOR contesta el 409 `CASH_MACHINE_FOLIOS_PENDING` (recorte R1). */
    private suspend fun <T> llamar(pedido: Request.Builder, conFoliosAMedias: String, leer: (String) -> T): Result<T> = withContext(Dispatchers.IO) {
        val venueId = secureStorage.venueId ?: return@withContext Result.failure(IllegalStateException("Sin sucursal activa"))
        val request = pedido.url("$baseUrl/mobile/venues/$venueId/cash-machine/binding")
            // R5#10: el 403 lo explica la hoja; nunca el diálogo de PIN de gerente del ForbiddenInterceptor.
            .header(ForbiddenInterceptor.LOCAL_ERROR_HEADER, "1")
            .build()
        try {
            client.newCall(request).execute().use { r ->
                val cuerpo = r.body?.string().orEmpty()
                when {
                    r.isSuccessful -> runCatching { leer(cuerpo) }
                    r.code == 403 -> Result.failure(IllegalStateException(ServerErrorText.sinAcceso(cuerpo) ?: TEXTO_SIN_PERMISO))
                    r.code == 409 && codigoDe(cuerpo) == CODIGO_FOLIOS_PENDIENTES -> Result.failure(IllegalStateException(conFoliosAMedias))
                    else -> Result.failure(IllegalStateException(ServerErrorText.fromResponseBody(cuerpo, "No se pudo. Inténtalo de nuevo.")))
                }
            }
        } catch (e: IOException) {
            Result.failure(e)
        }
    }

    private fun codigoDe(cuerpo: String): String? = runCatching { JSONObject(cuerpo).optString("code") }.getOrNull()

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
        const val CODIGO_FOLIOS_PENDIENTES = "CASH_MACHINE_FOLIOS_PENDING"
    }
}
