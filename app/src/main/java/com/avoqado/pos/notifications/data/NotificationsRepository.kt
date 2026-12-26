package com.avoqado.pos.notifications.data

import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.notifications.data.model.AppNotification
import com.avoqado.pos.notifications.data.model.NotificationsResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/** Los avisos y la [SecureStorage.generacion] (persona y sucursal) con que se pidieron. */
data class AvisosDeLaSesion(val sello: Long, val lista: List<AppNotification>)

@Singleton
class NotificationsRepository @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true }

    private val _avisos = MutableStateFlow<AvisosDeLaSesion?>(null)

    /** La lista con la sesión que la pidió; `null` = todavía no se ha leído ninguna. */
    val avisos: StateFlow<AvisosDeLaSesion?> = _avisos.asStateFlow()

    /** Sube al tocar «leer» y otra vez al contestar el SERVIDOR; con [leyendo] > 0 hay una lectura en camino. */
    private val lecturas = AtomicInteger()
    private val leyendo = AtomicInteger()

    suspend fun fetchNotifications(page: Int = 1, limit: Int = 50) {
        val (sello, accessToken) = secureStorage.selloYAccess()
        // hz:4e87da3e:D8: la lista de quien salió no se le enseña a quien entra: se vacía antes de pedir la suya.
        if (_avisos.value?.let { it.sello != sello } == true) clearCache()
        val token = accessToken ?: return
        val lecturasAlPedir = lecturas.get()

        try {
            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/notifications?page=$page&limit=$limit")
                .header("Authorization", "Bearer $token")
                .build()

            val (responseCode, body) = withContext(Dispatchers.IO) {
                client.newCall(request).execute().use { it.code to (it.body?.string() ?: "") }
            }
            if (responseCode in 200..299 && body.isNotEmpty()) {
                val result = json.decodeFromString<NotificationsResponse>(body)
                // Salió antes de que alguien leyera un aviso: lo regresaría a «sin leer». La siguiente consulta trae lo bueno.
                if (leyendo.get() > 0 || lecturas.get() != lecturasAlPedir) return
                // Una respuesta que salió con la sesión anterior tampoco se publica (hz:4e87da3e:D8).
                val publicada = secureStorage.siSigueLaGeneracion(sello) {
                    _avisos.value = AvisosDeLaSesion(sello, result.data.notifications)
                }
                if (!publicada) Log.d("🔔", "Avisos de una sesión que ya no está: no se enseñan")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("🔔", "❌ Notifications fetch error: ${e.message}")
        }
    }

    suspend fun markAsRead(notificationId: String) =
        marcar("$notificationId/read") { it.id == notificationId }

    suspend fun markAllAsRead() = marcar("mark-all-read") { true }

    /** Baja en la pantalla al toque y luego se lo dice al SERVIDOR. */
    private suspend fun marcar(ruta: String, cual: (AppNotification) -> Boolean) {
        val token = secureStorage.accessToken ?: return
        leyendo.incrementAndGet()
        lecturas.incrementAndGet()
        val ahora = java.time.Instant.now().toString()
        _avisos.update { a -> a?.copy(lista = a.lista.map { if (!it.isRead && cual(it)) it.copy(readAt = ahora) else it }) }

        try {
            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/notifications/$ruta")
                .header("Authorization", "Bearer $token")
                .patch("".toRequestBody("application/json".toMediaType()))
                .build()

            val responseCode = withContext(Dispatchers.IO) { client.newCall(request).execute().use { it.code } }
            if (responseCode !in 200..299) Log.e("🔔", "❌ $ruta: $responseCode")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("🔔", "❌ $ruta: ${e.message}")
        } finally {
            lecturas.incrementAndGet()
            leyendo.decrementAndGet()
        }
    }

    fun clearCache() {
        _avisos.value = null
    }
}
