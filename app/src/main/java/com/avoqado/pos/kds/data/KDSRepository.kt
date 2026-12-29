package com.avoqado.pos.kds.data

import android.util.Log
import com.avoqado.pos.BuildConfig
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.data.network.nuncaSalio
import com.avoqado.pos.kds.domain.CanalReparto
import com.avoqado.pos.kds.domain.EstadoRepartidor
import com.avoqado.pos.kds.domain.ImpresionReparto
import com.avoqado.pos.kds.domain.KDSOrder
import com.avoqado.pos.kds.domain.KDSOrderItem
import com.avoqado.pos.kds.domain.KDSOrderStatus
import com.avoqado.pos.kds.domain.PreparationLineaDelServidor
import com.avoqado.pos.kds.domain.Repartidor
import com.avoqado.pos.kds.domain.RetiroRespuesta
import com.avoqado.pos.kds.domain.TextosDeReparto
import com.avoqado.pos.tables.domain.etiquetaDeMesa
import com.avoqado.pos.tables.presentation.EN_EL_LOCAL
import com.avoqado.pos.tables.presentation.etiquetaConTipo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "🍳 KDS-Repo"

@Singleton
class KDSRepository @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
) {

    // MARK: - Base de las rutas (etapa 3)

    /**
     * `…/mobile/venues/<venue>/<resto>`. Los tests de JVM la apuntan a MockWebServer con `avoqado.test.baseUrl` (patrón
     * de `InventoryRepository.venueBaseUrl`). 🔴 Sólo en DEBUG: estas peticiones llevan el `Bearer` de la sesión.
     */
    private fun ruta(venueId: String, resto: String): String {
        val base = (if (BuildConfig.DEBUG) System.getProperty("avoqado.test.baseUrl") else null) ?: ApiConstants.BASE_URL
        return "$base/mobile/venues/$venueId/$resto"
    }

    private fun conEstacion(stationId: String?): String? =
        stationId?.let { "stationId=" + URLEncoder.encode(it, "UTF-8") }

    private fun sesion(): Pair<String, String>? {
        val venueId = secureStorage.venueId ?: return null
        val token = secureStorage.accessToken ?: return null
        return venueId to token
    }

    /** El cuerpo si fue 2xx; un «no» del servidor sale como [KdsHttpException] con su `code`; sin red, `IOException`. */
    private suspend fun ejecutar(request: Request): Result<String> = try {
        val (code, body) = withContext(Dispatchers.IO) {
            client.newCall(request).execute().use { response -> response.code to response.body?.string().orEmpty() }
        }
        if (code in 200..299) Result.success(body) else Result.failure(rechazo(code, body))
    } catch (e: CancellationException) {
        // Cerraron la pantalla a medio sondeo: la cancelación sigue su camino, no se disfraza de «sin red».
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    private fun rechazo(code: Int, body: String): KdsHttpException {
        val json = runCatching { JSONObject(body) }.getOrNull()
        val codigo = json?.optString("code")?.takeIf { it.isNotBlank() && it != "null" }
        // Las rutas de reparto sólo mandan `error`.
        val mensaje = listOf("message", "error").firstNotNullOfOrNull { k -> (json?.opt(k) as? String)?.takeIf { it.isNotBlank() && it != "null" } }
            ?: "Error del servidor ($code)"
        return KdsHttpException(code, codigo, mensaje, motivo = json?.optString("reason")?.takeIf { it.isNotBlank() && it != "null" })
    }

    /**
     * Una acción de la cocina: la pantalla explica su propio error, sin el diálogo global de permisos. [conGerente]: donde el negocio deja
     * que un gerente autorice con su PIN, el «no» de permisos abre su teclado.
     */
    private fun accion(url: String, token: String, metodo: String, cuerpo: JSONObject? = null, conGerente: Boolean = false): Request =
        Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .apply { if (!conGerente) header(ForbiddenInterceptor.LOCAL_ERROR_HEADER, "1") }
            .method(metodo, (cuerpo ?: JSONObject()).toString().toRequestBody("application/json".toMediaType()))
            .build()

    private fun comandas(body: String): List<KDSOrder> {
        val data = JSONObject(body).optJSONArray("data") ?: JSONArray()
        return (0 until data.length()).mapNotNull { parseOrder(data.getJSONObject(it)) }
    }

    private fun sinSesion(): Result<Nothing> = Result.failure(IllegalStateException("Sin sesión o sin sucursal"))

    // MARK: - Tablero por estación (etapa 3, spec §3)

    /**
     * Las comandas pendientes de UNA estación (más las «Sin estación»), de la más vieja a la más nueva. El servidor topa
     * en 100. `stationId = null` = todas (sólo lo usan las apps viejas).
     */
    data class BoardPage(val items: List<KDSOrder>, val total: Int? = null, val nextOffset: Int? = null,
        /** hz:6ee38407:D2 regla D: folios de esta estación que la cocina cerró en la última hora (sólo si se pidieron). */
        val cerradasRecientes: List<String> = emptyList())
    suspend fun fetchOrders(stationId: String? = null): Result<List<KDSOrder>> = fetchBoardPage(stationId).map { it.items }
    /** @param folios hz:6ee38407:D4: copias locales por las que se pregunta (sólo con [conCerradas]); el SERVIDOR dice cuáles cerró. */
    suspend fun fetchBoardPage(
        stationId: String?,
        offset: Int = 0,
        conCerradas: Boolean = false,
        folios: List<String> = emptyList(),
    ): Result<BoardPage> {
        require(offset in 0..1_000_000)
        val (venueId, token) = sesion() ?: return sinSesion()
        // #7: los folios cerrados sólo en la vuelta del sondeo (en cualquier página); cambiar de página o releer tras una acción no.
        val preguntas = if (conCerradas) folios.take(100).map { "folios=" + URLEncoder.encode(it, "UTF-8") } else emptyList()
        val consulta = (listOfNotNull("status=NEW,PREPARING,READY", conEstacion(stationId),
            "urgencyVersion=1", "kitchenDoneVersion=1", "finishVersion=1".takeIf { conCerradas }, "offset=$offset", "limit=100") + preguntas)
            .joinToString("&")
        val request = Request.Builder().url(ruta(venueId, "kds/orders?$consulta"))
            .header("Authorization", "Bearer $token").header(ForbiddenInterceptor.BACKGROUND_HEADER, "1").get().build()
        return ejecutar(request).mapCatching { body ->
            val json = JSONObject(body)
            val page = json.optJSONObject("page")
            // Aparte del arreglo de comandas: un campo raro aquí nunca tumba el tablero.
            val cerradas = json.optJSONArray("cerradasRecientes")
            BoardPage(comandas(body), page?.optInt("total")?.takeIf { it >= 0 },
                page?.let { if (it.isNull("nextOffset")) null else it.getInt("nextOffset") },
                (0 until (cerradas?.length() ?: 0)).mapNotNull { i -> cerradas?.optString(i)?.takeIf { it.isNotBlank() && it != "null" } })
        }.onFailure { Log.d(TAG, "Tablero no leído: ${it.message}") }
    }

    /**
     * Las 100 comandas activas MÁS NUEVAS, de todas las estaciones: lo que lee el vigilante de reparto.
     *
     * 🔴 Sin `urgencyVersion` a propósito. Con él el servidor ordena de la MÁS VIEJA a la más nueva (100 por página), y en un
     * negocio sin pantalla de cocina las comandas de reparto nunca se marcan LISTO: se acumulan y un pedido nuevo quedaría
     * fuera de la primera página. Sin él contesta la forma de las apps viejas: las 100 más nuevas (`listKdsOrders`).
     * Límite declarado: si llegan más de 100 mientras el aparato no ve al servidor, las de antes no entran.
     */
    suspend fun fetchLasMasNuevas(): Result<List<KDSOrder>> {
        val (venueId, token) = sesion() ?: return sinSesion()
        val request = Request.Builder().url(ruta(venueId, "kds/orders?status=NEW,PREPARING,READY"))
            .header("Authorization", "Bearer $token").header(ForbiddenInterceptor.BACKGROUND_HEADER, "1").get().build()
        return ejecutar(request).mapCatching { comandas(it) }
            .onFailure { Log.d(TAG, "Comandas de reparto no leídas: ${it.message}") }
    }

    /**
     * Los canales de reparto para decidir si el vigilante lee comandas. A diferencia de [fetchDeliveryChannels] (que la
     * pantalla de cocina usa para el botón de pausa y por eso lee un 403 como «sin control»), aquí CUALQUIER no-2xx es
     * un fallo: confundirlo con «no hay canales» apagaría la impresión en silencio. Con la cabecera de fondo: un 403 no
     * abre el diálogo global de permisos sobre la pantalla de cobro.
     */
    suspend fun leerCanalesParaImprimir(): Result<List<CanalReparto>> {
        val (venueId, token) = sesion() ?: return sinSesion()
        val request = Request.Builder().url(ruta(venueId, "delivery/channels"))
            .header("Authorization", "Bearer $token").header(ForbiddenInterceptor.BACKGROUND_HEADER, "1").get().build()
        return ejecutar(request).mapCatching { canales(it) }
    }

    private fun canales(body: String): List<CanalReparto> {
        val arreglo = JSONObject(body).optJSONArray("channels")
        return (0 until (arreglo?.length() ?: 0)).mapNotNull { i ->
            arreglo?.optJSONObject(i)?.let { o ->
                CanalReparto(
                    id = o.optString("id"),
                    proveedor = o.optString("provider"),
                    pausado = o.optString("status") == "PAUSED",
                    // `null` con pausado=true es la pausa INDEFINIDA del dashboard: se pinta como pausado pero SIN
                    // cuenta regresiva, porque no se va a reactivar sola y un reloj que no corre es una mentira.
                    pausadoHasta = o.optString("snoozedUntil").takeIf { it.isNotBlank() && it != "null" },
                    estado = o.optString("status").takeIf { it.isNotBlank() && it != "null" } ?: "ACTIVE",
                )
            }
        }
    }

    /** «Recientes»: las últimas 20 terminadas en 60 min, para deshacer un LISTO por error. */
    suspend fun fetchRecientes(stationId: String?): Result<List<KDSOrder>> {
        val (venueId, token) = sesion() ?: return sinSesion()
        // D17: esta app sabe regresar una comanda con tiempos (manda `expectedDoneAt`); el SERVIDOR sólo se las enseña a quien lo pide.
        val url = ruta(venueId, "kds/orders/recent") + "?" + listOfNotNull(conEstacion(stationId), "kitchenDoneVersion=1").joinToString("&")
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header(ForbiddenInterceptor.LOCAL_ERROR_HEADER, "1")
            .get()
            .build()
        return ejecutar(request).mapCatching(::comandas)
    }

    /** LISTO de un toque. Contesta la comanda como quedó; `null` si no se pudo leer. */
    suspend fun bumpOrder(orderId: String): Result<KDSOrder?> {
        val (venueId, token) = sesion() ?: return sinSesion()
        return ejecutar(accion(ruta(venueId, "kds/orders/$orderId/bump"), token, "POST"))
            .map { body -> runCatching { JSONObject(body).getJSONObject("data") }.getOrNull()?.let(::parseOrder) }
    }

    /**
     * «Deshacer»: la comanda terminada vuelve a la cocina. En una comanda con tiempos (D17) viaja la hora en que la cocina la
     * terminó, tal como se vio en «Recientes»: si otra pantalla ya la regresó y la volvieron a terminar, el SERVIDOR no deshace
     * ese Listo nuevo (Codex r1 #4).
     */
    suspend fun recall(kdsId: String, terminadaEnMillis: Long? = null): Result<Unit> {
        val (venueId, token) = sesion() ?: return sinSesion()
        val cuerpo = terminadaEnMillis?.let { JSONObject().put("expectedDoneAt", isoUtc(it)) }
        return ejecutar(accion(ruta(venueId, "kds/orders/$kdsId/recall"), token, "POST", cuerpo)).map { }
    }

    /**
     * hz:6ee38407:D2 «Terminar comanda»: todo lo que falta de la comanda con tiempos queda Listo, en UNA llamada directa al SERVIDOR.
     * Sólo con internet y NUNCA por la cola: sin respuesta no se reenvía sola. [vistas] es la revisión que vio la cocina de cada fila
     * (si algo cambió, 409 `KDS_FINISH_STALE`). Regla G: `200` legible = confirmado; sin respuesta, cualquier `5xx` (un 500 no prueba
     * que no se escribió) o cuerpo ilegible = incierto (no se afirma que no se terminó); un `4xx` = su mensaje.
     */
    suspend fun terminar(kdsId: String, vistas: List<FilaVista>): TerminarRespuesta {
        val (venueId, token) = sesion() ?: return TerminarRespuesta.Rechazado("Sin sesión o sin sucursal", null)
        val cuerpo = JSONObject().put("vistas", JSONArray(vistas.map { JSONObject().put("id", it.id).put("preparationRevision", it.preparationRevision) }))
        val peticion = accion(ruta(venueId, "kds/orders/$kdsId/finish"), token, "POST", cuerpo)
        // #9: cuerpo de una sola vez: OkHttp no reenvía solo este POST (503 con `Retry-After: 0`, conexión caída a media escritura).
        val unaVez = peticion.newBuilder().post(object : okhttp3.RequestBody() {
            private val original = peticion.body!!
            override fun contentType() = original.contentType()
            override fun contentLength() = original.contentLength()
            override fun writeTo(sink: okio.BufferedSink) = original.writeTo(sink)
            override fun isOneShot() = true
        }).build()
        // Conexión vieja del pool («unexpected end of stream», visto en un aparato): con el cuerpo de una sola vez OkHttp ya no reintenta,
        // así que UN reintento explícito, con el mismo cuerpo y las mismas vistas. Es seguro: el SERVIDOR contesta éxito si ya no queda
        // nada por terminar y 409 KDS_FINISH_STALE si la deshicieron entre los dos. Un tiempo agotado no se reintenta. Nunca más de 2.
        val primero = ejecutar(unaVez)
        val falla = primero.exceptionOrNull()
        val reintento = falla is java.io.IOException && falla !is java.io.InterruptedIOException
        val resultado = if (reintento) ejecutar(unaVez) else primero
        val respuesta = resultado.fold(
            onSuccess = { body ->
                runCatching { jsonTolerante.decodeFromString<TerminarCuerpo>(body).data }.getOrNull()
                    ?.let { TerminarRespuesta.Confirmado(it.terminada, it.pendientesDeLiberar, it.items) }
                    ?: TerminarRespuesta.Incierto
            },
            onFailure = { e ->
                if (e is KdsHttpException && e.status < 500) TerminarRespuesta.Rechazado(e.message.orEmpty(), e.codigo)
                else TerminarRespuesta.Incierto
            },
        )
        // Codex r5 #7: el primer intento pudo terminarla y un «no» del segundo no dice qué hizo aquél. Del reintento sólo vale el
        // «sí»; lo demás es «No se pudo confirmar» (y la pantalla relee).
        return if (reintento && respuesta !is TerminarRespuesta.Confirmado) TerminarRespuesta.Incierto else respuesta
    }

    /** Sólo para la respuesta de «Terminar comanda»: lo nuevo del SERVIDOR se ignora (el lector de `preparation` sigue estricto). */
    private val jsonTolerante = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    private fun isoUtc(millis: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(java.util.Date(millis))

    /** «Marcar todas listas». Devuelve cuántas terminó el servidor. Tope del servidor: 100 ids. */
    suspend fun bumpBatch(ids: List<String>): Result<Int> {
        val (venueId, token) = sesion() ?: return sinSesion()
        val cuerpo = JSONObject().put("ids", JSONArray(ids))
        return ejecutar(accion(ruta(venueId, "kds/orders/bump-batch"), token, "POST", cuerpo))
            .mapCatching { JSONObject(it).optJSONObject("data")?.optInt("completed", 0) ?: 0 }
    }

    /**
     * Prender/apagar la pantalla de una estación desde la tablet: el MISMO registro y las mismas reglas que el
     * dashboard (`printers:manage`; prender pasa por la puerta de lanzamiento y el plan Pro). 403 ⇒ `KdsHttpException`
     * con `KITCHEN_DISPLAY_NOT_RELEASED` o `KITCHEN_DISPLAY_REQUIRES_PRO`.
     */
    suspend fun setKitchenDisplay(stationId: String, enabled: Boolean): Result<Unit> {
        val (venueId, token) = sesion() ?: return sinSesion()
        val url = ruta(venueId, "print-stations/$stationId/kitchen-display")
        return ejecutar(accion(url, token, "PUT", JSONObject().put("enabled", enabled))).map { }
    }

    // MARK: - Create KDS order

    suspend fun createOrder(
        orderNumber: String,
        orderType: String,
        orderId: String?,
        items: List<KDSOrderItemRequest>,
    ): Result<Unit> {
        val venueId = secureStorage.venueId
            ?: return Result.failure(Exception("No venue selected"))
        val token = secureStorage.accessToken
            ?: return Result.failure(Exception("Not authenticated"))

        return try {
            val jsonBody = JSONObject().apply {
                put("orderNumber", orderNumber)
                put("orderType", orderType)
                if (orderId != null) put("orderId", orderId)
                put("items", JSONArray().apply {
                    items.forEach { item ->
                        put(JSONObject().apply {
                            put("productName", item.productName)
                            put("quantity", item.quantity)
                            if (item.modifiers.isNotEmpty()) {
                                put("modifiers", JSONArray(item.modifiers))
                            }
                            if (!item.notes.isNullOrBlank()) {
                                put("notes", item.notes)
                            }
                        })
                    }
                })
            }

            val requestBody = jsonBody.toString()
                .toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/venues/$venueId/kds/orders")
                .header("Authorization", "Bearer $token")
                .post(requestBody)
                .build()

            val code = withContext(Dispatchers.IO) {
                client.newCall(request).execute().code
            }

            if (code in 200..299) {
                Log.d(TAG, "KDS order created: #$orderNumber")
                Result.success(Unit)
            } else {
                Log.e(TAG, "Create failed: $code")
                Result.failure(Exception("Error al crear orden KDS ($code)"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Create error: ${e.message}")
            Result.failure(e)
        }
    }

    // MARK: - Parse helpers

    private fun parseOrder(json: JSONObject): KDSOrder? {
        return try {
            val id = json.getString("id")
            val orderNumber = json.getString("orderNumber")
            val orderType = json.optString("orderType", "DINE_IN")
            val statusStr = json.getString("status")
            val status = try { KDSOrderStatus.valueOf(statusStr) } catch (_: Exception) { KDSOrderStatus.NEW }

            val itemsArray = json.optJSONArray("items") ?: JSONArray()
            val items = (0 until itemsArray.length()).mapNotNull { parseItem(itemsArray.getJSONObject(it)) }

            val createdAt = parseIsoDate(json.getString("createdAt"))
            val startedAt = json.optString("startedAt", "").takeIf { it.isNotEmpty() && it != "null" }?.let { parseIsoDate(it) }
            val completedAt = json.optString("completedAt", "").takeIf { it.isNotEmpty() && it != "null" }?.let { parseIsoDate(it) }

            // KDS 3.6: la comanda de una mesa dice cuál («Mesa 8»), no «En el local». Servidor viejo = sin el campo.
            val mesa = json.optString("tableNumber", "").takeIf { it.isNotBlank() && it != "null" }
            // Cuenta con nombre: el SERVIDOR manda la etiqueta aditiva («Juan» en una ficha); uno viejo, sólo el número.
            val etiqueta = json.optString("etiqueta", "").takeIf { it.isNotBlank() && it != "null" }
            val displayType = tipoDeLaComanda(etiqueta, mesa, orderType)

            KDSOrder(
                id = id,
                orderId = json.optString("orderId", "").takeIf { it.isNotEmpty() && it != "null" },
                needsAcceptance = json.optBoolean("needsAcceptance", false),
                needsPrint = json.optBoolean("needsPrint", false),
                orderNumber = orderNumber,
                orderType = displayType,
                // QA del conjunto 3 (21-nov): el orden dentro de la tarjeta es el de la ronda (el id del renglón de la comanda), no el
                // que devuelve la base: actualizar un producto lo movía al final y el 2.º toque de una ráfaga caía en otro.
                items = items.sortedBy { it.id },
                createdAt = createdAt,
                status = status,
                startedAt = startedAt,
                completedAt = completedAt,
                sourceKey = json.optString("sourceKey", "").takeIf { it.isNotEmpty() && it != "null" },
                printStationId = json.optString("printStationId", "").takeIf { it.isNotEmpty() && it != "null" },
                preparationVersion = json.optInt("preparationVersion", 0),
                impresionReparto = json.optJSONObject("impresionReparto")?.let { r ->
                    ImpresionReparto(
                        proveedor = r.optString("proveedor", "").takeIf { it.isNotBlank() && it != "null" },
                        estacionUnicaId = r.optString("estacionUnicaId", "").takeIf { it.isNotBlank() && it != "null" },
                        empaque = r.optBoolean("empaque", true),
                        empaqueEstacionId = r.optString("empaqueEstacionId", "").takeIf { it.isNotBlank() && it != "null" },
                    )
                },
                customerName = json.optString("customerName", "").takeIf { it.isNotBlank() && it != "null" },
                customerContact = json.optString("customerContact", "").takeIf { it.isNotBlank() && it != "null" },
                canCancelDelivery = json.optBoolean("canCancelDelivery", false),
            )
        } catch (e: Exception) {
            Log.e(TAG, "Parse order error: ${e.message}")
            null
        }
    }

    private fun parseItem(json: JSONObject): KDSOrderItem? {
        return try {
            KDSOrderItem(
                id = json.getString("id"),
                productName = json.getString("productName"),
                quantity = json.getInt("quantity"),
                modifiers = parseKdsModifiers(json.optJSONArray("modifiers")),
                notes = json.optString("notes", "").takeIf { it.isNotEmpty() && it != "null" },
                productId = json.optString("productId", "").takeIf { it.isNotEmpty() && it != "null" },
                categoryId = json.optString("categoryId", "").takeIf { it.isNotEmpty() && it != "null" },
                course = json.optString("course", "").takeIf { it.isNotBlank() && it != "null" },
                orderItemId = json.optString("orderItemId", "").takeIf { it.isNotBlank() && it != "null" },
                externalId = json.optString("externalId", "").takeIf { it.isNotBlank() && it != "null" },
                orderPromotionId = json.optString("orderPromotionId", "").takeIf { it.isNotBlank() && it != "null" },
                serviceCourse = json.optJSONObject("serviceCourse")?.let {
                    kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                        .decodeFromString<com.avoqado.pos.pos.data.model.ServiceCourseSnapshot>(it.toString())
                },
                preparation = json.optJSONObject("preparation")?.let {
                    kotlinx.serialization.json.Json.decodeFromString<com.avoqado.pos.kds.domain.PreparationCounts>(it.toString())
                },
                preparationRevision = json.optInt("preparationRevision", 0),
                stationCount = json.optInt("stationCount", 0).takeIf { it >= 1 },
                removedAt = json.optString("removedAt", "").takeIf { it.isNotBlank() && it != "null" },
                canReportOutOfStock = json.optBoolean("canReportOutOfStock", false),
                lineActionState = json.optString("lineActionState", "").takeIf { it.isNotBlank() && it != "null" },
                lineActionAttempts = json.optInt("lineActionAttempts", 0).takeIf { it >= 1 },
                canRetryAt = isoEstricto(json.optString("canRetryAt")),
            )
        } catch (e: Exception) {
            Log.e(TAG, "Parse item error: ${e.message}")
            null
        }
    }

    /** Ilegible = no se sabe, nunca «ahora» (como [parseIsoDate]): con «ahora» se ofrecería reintentar antes de tiempo. */
    private fun isoEstricto(iso: String): Long? = runCatching { java.time.Instant.parse(iso).toEpochMilli() }.getOrNull()

    private fun parseIsoDate(iso: String): Long {
        return try {
            java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }.parse(iso)?.time ?: System.currentTimeMillis()
        } catch (_: Exception) {
            try {
                java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                }.parse(iso)?.time ?: System.currentTimeMillis()
            } catch (_: Exception) {
                System.currentTimeMillis()
            }
        }
    }

    // MARK: - «Repartidor» y «No tengo este producto»

    /** Quién recoge el pedido. Se pregunta en vivo: nada de esto se guarda en el aparato. */
    suspend fun repartidor(kdsId: String): EstadoRepartidor {
        val (venueId, token) = sesion() ?: return EstadoRepartidor.Rechazado("Sin sesión o sin sucursal")
        val peticion = Request.Builder().url(ruta(venueId, "kds/orders/$kdsId/courier"))
            .header("Authorization", "Bearer $token").header(ForbiddenInterceptor.LOCAL_ERROR_HEADER, "1").build()
        return ejecutar(peticion).fold(
            onSuccess = { body ->
                runCatching {
                    val data = JSONObject(body).getJSONObject("data")
                    val repartidor = data.optJSONObject("courier")?.let(::leerRepartidor)
                    when {
                        !data.getBoolean("supported") -> EstadoRepartidor.NoDisponible
                        repartidor == null || repartidor == Repartidor() -> EstadoRepartidor.SinAsignar
                        else -> EstadoRepartidor.Asignado(repartidor)
                    }
                }.getOrDefault(EstadoRepartidor.SinRespuesta)
            },
            onFailure = { e ->
                when {
                    e is KdsHttpException && e.status < 500 -> EstadoRepartidor.Rechazado(enEspanol(e))
                    nuncaSalio(e) -> EstadoRepartidor.SinConexion
                    else -> EstadoRepartidor.SinRespuesta
                }
            },
        )
    }

    /** Los «no» de sesión y permiso llegan en inglés. */
    private fun enEspanol(e: KdsHttpException) =
        if (e.status == 401) "Tu sesión expiró. Vuelve a entrar." else ServerErrorText.humanize(e.message, "No tienes permiso para hacer esto.")

    private fun leerRepartidor(json: JSONObject): Repartidor {
        fun JSONObject.texto(k: String) = optString(k).trim().takeIf { it.isNotEmpty() && it != "null" }
        val vehiculo = json.optJSONObject("vehicle")
        return Repartidor(
            nombre = json.texto("name"),
            vehiculo = listOfNotNull(vehiculo?.texto("make"), vehiculo?.texto("model")).joinToString(" ").ifEmpty { null },
            placas = vehiculo?.texto("licensePlate"),
            telefono = json.texto("phone"),
            pin = json.texto("phoneCode"),
        )
    }

    /**
     * «No tengo este producto»: el SERVIDOR le avisa a la app de reparto y mueve el dinero. [intentoVisto] = el intento que la persona
     * tenía a la vista al tocar «Reintentar»; `null` = primer aviso. Repetir la misma petición es seguro: el SERVIDOR contesta cómo va
     * sin volver a avisar, y el reintento sólo pasa si ese intento sigue siendo el último.
     */
    suspend fun noTengo(kdsId: String, itemId: String, intentoVisto: Int? = null): RetiroRespuesta {
        val (venueId, token) = sesion() ?: return RetiroRespuesta.Rechazado("Sin sesión o sin sucursal")
        val url = ruta(venueId, "kds/orders/$kdsId/items/$itemId/out-of-stock" + if (intentoVisto == null) "" else "/retry")
        return ejecutar(accion(url, token, "POST", intentoVisto?.let { JSONObject().put("expectedAttempt", it) })).fold(
            onSuccess = { body ->
                // 202 trae cómo va el aviso (`state`); 200, la comanda. «Retirado» sólo si el producto ya viene quitado en ella.
                val data = runCatching { JSONObject(body).getJSONObject("data") }.getOrNull()
                if (data?.has("state") == true) RetiroRespuesta.EnCurso(data.optString("state"),
                    data.optInt("attempts", 0).takeIf { it >= 1 }, isoEstricto(data.optString("canRetryAt")))
                else data?.let(::parseOrder)?.items?.firstOrNull { it.id == itemId && it.removedAt != null }
                    ?.let { RetiroRespuesta.Retirado(it) } ?: RetiroRespuesta.Incierto
            },
            onFailure = { e ->
                when {
                    nuncaSalio(e) -> RetiroRespuesta.NoSalio
                    // «Ese intento ya no es el último»: pudo ser este mismo toque, con su respuesta perdida. El tablero dice cómo quedó.
                    e !is KdsHttpException || e.codigo == "RETRY_NOT_ELIGIBLE" -> RetiroRespuesta.Incierto
                    e.codigo == "PROVIDER_REJECTED" -> RetiroRespuesta.NoAceptado(yaEstabaListo = e.motivo == "ALREADY_READY")
                    // Con este código el SERVIDOR afirma que no salió nada.
                    e.status < 500 || e.codigo == "PROVIDER_NOT_CONTACTED" -> RetiroRespuesta.Rechazado(enEspanol(e))
                    else -> RetiroRespuesta.Incierto
                }
            },
        )
    }

    // MARK: - Responder a un pedido de delivery

    /**
     * "Sí lo preparo." Sólo hace falta en canales configurados en MANUAL, donde el sistema
     * NO acepta solo y el plazo del proveedor (~11.5 min en Uber) está corriendo.
     */
    suspend fun acceptDeliveryOrder(orderId: String): Result<Unit> =
        responderDelivery(orderId, "accept", null)

    /**
     * "No puedo prepararlo." El SERVIDOR decide si eso significa rechazar (antes de aceptar)
     * o cancelar (después): la cocina sólo dice que no puede, no tiene por qué conocer el
     * protocolo del proveedor para avisar que se acabó la carne.
     *
     * [cancelarAceptado]: la persona eligió «Cancelar pedido». Sin eso, uno que otra pantalla acaba de aceptar no se cancela.
     */
    suspend fun denyDeliveryOrder(orderId: String, reason: String = "OUT_OF_ITEMS", cancelarAceptado: Boolean = false): Result<Unit> =
        responderDelivery(orderId, "deny", JSONObject().put("reason", reason).apply { if (cancelarAceptado) put("cancelAccepted", true) })

    /**
     * "Me saturé": frena los pedidos de reparto durante `minutos`.
     *
     * 🔴 NO se encola offline, a propósito. Pausar sólo cuenta si el marketplace se entera,
     * y eso necesita red — igual que el cobro con tarjeta. Un intent encolado le diría al
     * cocinero "listo, ya no entran pedidos" mientras siguen entrando: es la clase de
     * mentira que la regla de offline-first prohíbe explícitamente ("jamás pintes un éxito
     * encolado como algo que ya ocurrió"). Sin red, el error se ve tal cual.
     */
    suspend fun snoozeDelivery(linkId: String, minutos: Int): Result<Unit> {
        val venueId = secureStorage.venueId ?: return Result.failure(Exception("No venue selected"))
        val token = secureStorage.accessToken ?: return Result.failure(Exception("Not authenticated"))

        return try {
            val cuerpo = JSONObject().apply { put("minutos", minutos) }
            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/venues/$venueId/delivery/channels/$linkId/snooze")
                .header("Authorization", "Bearer $token")
                .post(cuerpo.toString().toRequestBody("application/json".toMediaType()))
                .build()
            ejecutarCanal(request, "snooze")
        } catch (e: Exception) {
            Log.e(TAG, "snoozeDelivery falló", e)
            Result.failure(e)
        }
    }

    /** "Ya nos pusimos al día." Sólo cancela una pausa CON reloj; la del dashboard no. */
    suspend fun reanudarDelivery(linkId: String): Result<Unit> {
        val venueId = secureStorage.venueId ?: return Result.failure(Exception("No venue selected"))
        val token = secureStorage.accessToken ?: return Result.failure(Exception("Not authenticated"))

        return try {
            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/venues/$venueId/delivery/channels/$linkId/snooze")
                .header("Authorization", "Bearer $token")
                .delete()
                .build()
            ejecutarCanal(request, "reanudar")
        } catch (e: Exception) {
            Log.e(TAG, "reanudarDelivery falló", e)
            Result.failure(e)
        }
    }

    /** Los canales de reparto del venue, con su estado y hasta cuándo dura la pausa. */
    suspend fun fetchDeliveryChannels(): Result<List<CanalReparto>> {
        val venueId = secureStorage.venueId ?: return Result.failure(Exception("No venue selected"))
        val token = secureStorage.accessToken ?: return Result.failure(Exception("Not authenticated"))

        return try {
            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/venues/$venueId/delivery/channels")
                .header("Authorization", "Bearer $token")
                .get()
                .build()

            // Forma EXPLÍCITA (`response ->`), no `it`: la corta rompe la inferencia de
            // tipos de Kotlin dentro de `use { }`. Es la misma trampa que ya documentaba
            // `responderDelivery` unas líneas abajo.
            val (code, body) = withContext(Dispatchers.IO) {
                client.newCall(request).execute().use { response ->
                    response.code to response.body?.string().orEmpty()
                }
            }

            if (code !in 200..299) {
                // 403 = este puesto no tiene el permiso, o el venue no tiene el plan. No es
                // un error que valga la pena gritarle a la cocina: simplemente no hay control.
                Log.d(TAG, "fetchDeliveryChannels: $code")
                return Result.success(emptyList())
            }

            Result.success(canales(body))
        } catch (e: Exception) {
            Log.e(TAG, "fetchDeliveryChannels falló", e)
            Result.failure(e)
        }
    }

    /**
     * "Yo imprimo esta comanda." Devuelve `true` sólo si este aparato ganó la carrera.
     *
     * Perder es el resultado NORMAL para todas las tablets menos una, así que no es un error:
     * el servidor responde 200 con `claimed:false` y aquí se traduce a `false`, no a una
     * excepción que pintaría una falla cada vez que otra tablet fue más rápida.
     */
    /** El venue actual, para que el despachador de comandas baje su configuración de ruteo. */
    fun venueIdActual(): String? = secureStorage.venueId

    suspend fun reclamarImpresion(kdsId: String, deviceId: String): Boolean {
        val venueId = secureStorage.venueId ?: return false
        val token = secureStorage.accessToken ?: return false
        return try {
            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/venues/$venueId/kds/orders/$kdsId/claim-print")
                .header("Authorization", "Bearer $token")
                .post(JSONObject().put("deviceId", deviceId).toString().toRequestBody("application/json".toMediaType()))
                .build()
            val (code, body) = withContext(Dispatchers.IO) {
                client.newCall(request).execute().use { response ->
                    response.code to response.body?.string().orEmpty()
                }
            }
            code in 200..299 && runCatching { JSONObject(body).optBoolean("claimed") }.getOrDefault(false)
        } catch (e: Exception) {
            // Sin red no se reclama nada. NO se imprime a ciegas: dos tablets offline
            // sacarían el mismo papel y nadie se enteraría.
            Log.d(TAG, "reclamarImpresion falló: ${e.message}")
            false
        }
    }

    /** "Ya salió el papel" / "no pude". Ambas son best-effort: no pueden tumbar la cocina. */
    suspend fun marcarImpresion(kdsId: String, deviceId: String, accion: String) {
        val venueId = secureStorage.venueId ?: return
        val token = secureStorage.accessToken ?: return
        runCatching {
            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/venues/$venueId/kds/orders/$kdsId/$accion")
                .header("Authorization", "Bearer $token")
                .post(JSONObject().put("deviceId", deviceId).toString().toRequestBody("application/json".toMediaType()))
                .build()
            withContext(Dispatchers.IO) { client.newCall(request).execute().use { it.close() } }
        }.onFailure { Log.d(TAG, "marcarImpresion($accion) falló: ${it.message}") }
    }

    private suspend fun ejecutarCanal(request: Request, accion: String): Result<Unit> {
        val (code, body) = withContext(Dispatchers.IO) {
            client.newCall(request).execute().use { response ->
                response.code to response.body?.string().orEmpty()
            }
        }
        return if (code in 200..299) {
            Log.d(TAG, "Canal $accion OK")
            Result.success(Unit)
        } else {
            // El servidor explica QUÉ pasa —por ejemplo, que esa pausa la puso el dueño y
            // no se puede deshacer desde aquí—. Se propaga tal cual.
            val msg = runCatching { JSONObject(body).optString("message").ifBlank { JSONObject(body).optString("error") } }
                .getOrNull()?.takeIf { it.isNotBlank() }
                ?: "No se pudo $accion el reparto ($code)"
            Log.e(TAG, "Canal $accion falló: $code - $body")
            Result.failure(Exception(msg))
        }
    }

    /** Los «no» regresan como [KdsHttpException] con el texto del SERVIDOR, que está escrito para leerse en la cocina. */
    private suspend fun responderDelivery(orderId: String, respuesta: String, cuerpo: JSONObject?): Result<Unit> {
        val (venueId, token) = sesion() ?: return sinSesion()
        return ejecutar(accion(ruta(venueId, "orders/$orderId/delivery/$respuesta"), token, "POST", cuerpo, conGerente = true)).fold(
            // Sólo el `ok` del SERVIDOR dice que sí: un 200 de otra cosa (el portal del WiFi) no prueba nada.
            onSuccess = { body ->
                if (runCatching { JSONObject(body).getBoolean("ok") }.getOrDefault(false)) Result.success(Unit)
                else Result.failure(Exception(TextosDeReparto.PEDIDO_SIN_CONFIRMAR))
            },
            onFailure = { e ->
                Log.e(TAG, "responderDelivery($respuesta) falló", e)
                Result.failure(when {
                    nuncaSalio(e) -> Exception(TextosDeReparto.PEDIDO_SIN_CONEXION)
                    // Un 5xx sin código, uno de la propia app de reparto o una respuesta tardía no dicen si se enteró.
                    e is KdsHttpException && (e.status < 500 || (e.codigo != null && e.codigo != "RESULTADO_TARDIO" && !e.codigo.startsWith("HTTP 5"))) ->
                        KdsHttpException(e.status, e.codigo, enEspanol(e))
                    else -> Exception(TextosDeReparto.PEDIDO_SIN_CONFIRMAR)
                })
            },
        )
    }
}

/**
 * 🔴 Los modificadores llegan como lista de TEXTOS. Esta función además tolera la forma de
 * objeto (`{"name":…,"quantity":…}`) porque las comandas de marketplace se guardaron así
 * hasta el 2026-08-20, y `getString()` sobre un objeto de JSON devuelve su JSON CRUDO — que
 * es literalmente lo que la cocina vio en pantalla en una Sunmi D3 con un pedido de Uber.
 *
 * El server ya normaliza al escribir (`toKdsModifierLabels`), así que esto es la red de
 * abajo: un aparato sigue leyendo filas viejas, y de todos modos el cliente nunca debe
 * pintar JSON crudo a un cocinero. Espejo exacto de iOS `parseModifiers`.
 */
internal fun parseKdsModifiers(array: JSONArray?): List<String> {
    if (array == null) return emptyList()
    return (0 until array.length()).mapNotNull { index ->
        when (val raw = array.opt(index)) {
            null, JSONObject.NULL -> null
            is JSONObject -> {
                val name = raw.optString("name").trim()
                if (name.isEmpty()) {
                    null
                } else {
                    val quantity = raw.optInt("quantity", 1)
                    if (quantity > 1) "${quantity}x $name" else name
                }
            }
            else -> raw.toString().trim().takeIf { it.isNotEmpty() }
        }
    }

}

// MARK: - Request model

data class KDSOrderItemRequest(
    val productName: String,
    val quantity: Int,
    val modifiers: List<String> = emptyList(),
    val notes: String? = null,
)

/** hz:6ee38407:D2: lo que vio la cocina de una fila al tocar «Terminar comanda». */
data class FilaVista(val id: String, val preparationRevision: Int)

/** hz:6ee38407:D2 regla G: qué se sabe después de «Terminar comanda». */
sealed interface TerminarRespuesta {
    /** El SERVIDOR la terminó (o ya no quedaba nada). `terminada = false`: algo de varias estaciones lo tiene que liberar la caja. */
    data class Confirmado(val terminada: Boolean, val pendientesDeLiberar: List<String>, val items: List<PreparationLineaDelServidor>) : TerminarRespuesta
    /** No se sabe si se terminó: no se reenvía sola; se relee el tablero cuando vuelva la red. */
    data object Incierto : TerminarRespuesta
    /** Un `4xx`: el SERVIDOR dijo que no y no escribió nada. */
    data class Rechazado(val mensaje: String, val codigo: String?) : TerminarRespuesta
}

@kotlinx.serialization.Serializable
private data class TerminarCuerpo(val data: TerminarDatos)

@kotlinx.serialization.Serializable
private data class TerminarDatos(val terminada: Boolean, val pendientesDeLiberar: List<String> = emptyList(),
    val items: List<PreparationLineaDelServidor>)

/** Un «no» del servidor con su código (`{ message, code }` del manejador global). */
class KdsHttpException(val status: Int, val codigo: String?, message: String, val motivo: String? = null) : Exception(message)

/**
 * Lo que la pantalla de cocina dice arriba de una comanda. Ola 9 (Codex r13 #4): el nombre de la cuenta del SERVIDOR (`etiqueta`) sólo
 * cuando dice otra cosa que el número de la mesa (una ficha con nombre, «Juan»); una mesa se nombra con la regla del POS
 * ([etiquetaDeMesa], hz:3a60856a:D4: «mesa-3» ⇒ «Mesa 3», «Table 2» ⇒ «Mesa 2», «Bar 1» tal cual), igual que el resto del POS. Sin mesa,
 * el tipo de la orden. hz:0dc01bdd:D1: con mesa, el tipo va detrás sólo si no se queda ahí («Mesa 8 · Para llevar»).
 */
internal fun tipoDeLaComanda(etiqueta: String?, mesa: String?, orderType: String): String = when {
    mesa != null -> etiquetaConTipo(etiqueta?.takeIf { it != mesa } ?: etiquetaDeMesa(mesa), orderType)
    etiqueta != null -> etiqueta
    else -> when (orderType) {
        "DINE_IN" -> EN_EL_LOCAL
        "TAKEOUT" -> "Para llevar"
        "DELIVERY" -> "A domicilio"
        // Pedido de la tienda web (1c): el cliente lo recoge, no es de una app de delivery.
        "PICKUP" -> "Para recoger"
        else -> orderType
    }
}
