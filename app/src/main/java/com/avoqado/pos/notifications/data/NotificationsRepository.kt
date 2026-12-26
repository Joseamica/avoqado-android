package com.avoqado.pos.notifications.data

import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.conSello
import com.avoqado.pos.notifications.data.model.AppNotification
import com.avoqado.pos.notifications.data.model.NotificationsResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Los avisos y la [SecureStorage.generacion] (persona y sucursal) con que se pidieron. [horaDelServidor]: la de su respuesta, para no
 * depender del reloj del aparato. [turno]: el orden en que salió la consulta.
 */
data class AvisosDeLaSesion(val sello: Long, val lista: List<AppNotification>, val horaDelServidor: Long? = null, val turno: Int = 0)

@Singleton
class NotificationsRepository @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true }

    private val _avisos = MutableStateFlow<AvisosDeLaSesion?>(null)

    /** La lista con la sesión que la pidió; `null` = todavía no se ha leído ninguna. */
    val avisos: StateFlow<AvisosDeLaSesion?> = _avisos.asStateFlow()

    private val turnos = AtomicInteger()

    /** Las consultas hasta este turno salieron antes de que terminara «Marcar todo»: pueden traer sin leer lo que ya no lo está. */
    private val caducas = AtomicInteger()
    private val unMarcarTodo = Mutex()

    /** Lo que se leyó aquí: una consulta que salió antes lo trae todavía sin leer. Si el SERVIDOR no lo recibió, se olvida. */
    private val leidosAqui: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun leido(a: AppNotification) = if (a.isRead) a else a.copy(readAt = java.time.Instant.now().toString())

    suspend fun fetchNotifications(page: Int = 1, limit: Int = 50) {
        val (sello, accessToken) = secureStorage.selloYAccess()
        // hz:4e87da3e:D8: la lista de quien salió no se le enseña a quien entra: se vacía antes de pedir la suya.
        if (_avisos.value?.let { it.sello != sello } == true) clearCache()
        val token = accessToken ?: return
        val turno = turnos.incrementAndGet()

        try {
            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/notifications?page=$page&limit=$limit")
                .header("Authorization", "Bearer $token")
                .build()

            val (responseCode, hora, body) = withContext(Dispatchers.IO) {
                client.newCall(request).execute().use { Triple(it.code, it.headers.getDate("Date")?.time, it.body?.string() ?: "") }
            }
            if (responseCode in 200..299 && body.isNotEmpty()) {
                val result = json.decodeFromString<NotificationsResponse>(body)
                // Una respuesta que salió con la sesión anterior tampoco se publica (hz:4e87da3e:D8).
                val publicada = secureStorage.siSigueLaGeneracion(sello) {
                    _avisos.update { a ->
                        // Contestó tarde: «Marcar todo» la dejó vieja, o ya se publicó una que salió después.
                        if (turno <= caducas.get() || (a != null && a.sello == sello && a.turno > turno)) a
                        else AvisosDeLaSesion(sello, result.data.notifications.map { if (it.id in leidosAqui) leido(it) else it }, hora, turno)
                    }
                }
                if (!publicada) Log.d("🔔", "Avisos de una sesión que ya no está: no se enseñan")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("🔔", "❌ Notifications fetch error: ${e.message}")
        }
    }

    suspend fun markAsRead(notificationId: String) = marcar("$notificationId/read") { it.id == notificationId }

    /** Marca también los que todavía no llegaban a esta lista, así que se vuelve a pedir. */
    suspend fun markAllAsRead() {
        // De uno en uno: con dos toques, el primero en terminar no abre la puerta mientras viaja el segundo.
        unMarcarTodo.withLock {
            caducas.set(Int.MAX_VALUE) // mientras viaja no se publica ninguna lista
            try {
                marcar("mark-all-read") { true }
            } finally {
                caducas.set(turnos.get())
            }
        }
        fetchNotifications()
    }

    /** Baja en la pantalla al toque y luego se lo dice al SERVIDOR. */
    private suspend fun marcar(ruta: String, cual: (AppNotification) -> Boolean) {
        val (sello, accessToken) = secureStorage.selloYAccess()
        val token = accessToken ?: return
        val estos = _avisos.value?.lista.orEmpty().filter { !it.isRead && cual(it) }.map { it.id }.toSet()
        // Primero se anota y luego se pinta: una consulta que publique en medio ya los trae leídos.
        leidosAqui += estos
        _avisos.update { a -> a?.copy(lista = a.lista.map { if (it.id in estos) leido(it) else it }) }

        var recibido = false
        try {
            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/notifications/$ruta")
                // Quien toca es quien lee: si entra otra persona antes de que salga, no le marca los suyos.
                .conSello(sello)
                .header("Authorization", "Bearer $token")
                .patch("".toRequestBody("application/json".toMediaType()))
                .build()

            val responseCode = withContext(Dispatchers.IO) { client.newCall(request).execute().use { it.code } }
            recibido = responseCode in 200..299
            if (!recibido) Log.e("🔔", "❌ $ruta: $responseCode")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("🔔", "❌ $ruta: ${e.message}")
        } finally {
            if (!recibido) leidosAqui -= estos
        }
    }

    fun clearCache() {
        _avisos.value = null
    }
}
