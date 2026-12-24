package com.avoqado.pos.transactions.data

import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.conPagadosAlLlegar
import com.avoqado.pos.core.data.network.TokenRefreshAuthenticator
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.transactions.data.model.ConsultaDeVentas
import com.avoqado.pos.transactions.data.model.PaginationMeta
import com.avoqado.pos.transactions.data.model.ReceiptLinkResponse
import com.avoqado.pos.transactions.data.model.ResultadoLigaRecibo
import com.avoqado.pos.transactions.data.model.Transaction
import com.avoqado.pos.transactions.data.model.TransactionDetailResponse
import com.avoqado.pos.transactions.data.model.TransactionsResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.avoqado.pos.core.data.network.ClaseDeFallo
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.core.data.network.LecturaFallida
import com.avoqado.pos.core.data.network.leerCancelable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.transactions.data.model.PendingCustomerAssignment
import okhttp3.Authenticator
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** El SERVIDOR contestó y la venta nueva de un cambio no tiene pago cobrado: espera la diferencia o se canceló (F4, 28-oct). */
/** Lo que dejó UNA lectura del detalle. `sinRespuesta`: nadie contestó. */
data class LecturaDeDetalle(val transaccion: Transaction?, val sinRespuesta: Boolean = false)

class ExchangeOrderNotCharged(val cancelled: Boolean) : Exception()

@Singleton
class TransactionRepository @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
) {
    // 🔴 AQUÍ NO VA `coerceInputValues`, y la razón es dinero.
    //
    // Se puso el 2026-09-11 para que un `"modifiers":[{"name":null}]` no tumbara la venta
    // entera, y una auditoría (Codex gpt-6-astra) lo marcó P1 el mismo día: la coerción NO
    // distingue el nombre de un modificador del IMPORTE de la venta. Un `"amount": null`
    // caería a `0.0`, el total pasaría de $110 a $10 y la pantalla lo presentaría como
    // **«Cortesía»** (`TransactionDetailSheet.kt`), con una explicación falsa y sin que
    // nada falle. Convierte un error de contrato en información financiera creíble.
    //
    // El defecto real se arregla en el campo, no en el parser: `TransactionItemModifier.name`
    // es anulable y con eso basta — lo prueba `TransactionDecodeNullsTest`, que pasa SIN
    // coerción. Tolerar nulos se hace campo por campo, nunca en bloque sobre dinero.
    private val json = Json { ignoreUnknownKeys = true }
    internal var baseUrl = ApiConstants.BASE_URL

    private val _transactions = MutableStateFlow<List<Transaction>>(emptyList())
    val transactions: StateFlow<List<Transaction>> = _transactions.asStateFlow()

    private val _isLoading = MutableStateFlow(false)

    /**
     * Va en camino la primera página. Con la lista de la consulta vigente a la vista la recarga es silenciosa (spec
     * refresco §6): lo decide la pantalla, que sólo enseña el esqueleto si no tiene lista de esa consulta (D18).
     */
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _isLoadingMore = MutableStateFlow(false)
    val isLoadingMore: StateFlow<Boolean> = _isLoadingMore.asStateFlow()

    private val _falloDeCarga = MutableStateFlow<FalloDeLectura?>(null)

    /**
     * D18 (3-nov): por qué falló la ÚLTIMA carga de la primera página —sin red, o el servidor contestó mal— y `null` si
     * salió bien. La lista NO se borra al fallar. Con la lista vacía, esto es lo que la pantalla dice en vez de «Sin
     * transacciones», que sería mentira: no se sabe si hay ventas.
     */
    val falloDeCarga: StateFlow<FalloDeLectura?> = _falloDeCarga.asStateFlow()

    private val _consultaDeLaLista = MutableStateFlow<ConsultaDeVentas?>(null)

    /** D18 (Codex r1 #1 y #3): de qué consulta es la lista. La pantalla sólo la enseña bajo la consulta vigente. */
    val consultaDeLaLista: StateFlow<ConsultaDeVentas?> = _consultaDeLaLista.asStateFlow()

    /** La consulta que pediría [fetchTransactions] con [search] en la sesión de este momento. */
    fun consultaPara(search: String?): ConsultaDeVentas =
        ConsultaDeVentas.de(secureStorage.venueId, secureStorage.userId, search)

    private var currentPage = 1
    private var hasMore = true
    private val pageSize = 20

    private val _paginasCargadas = MutableStateFlow(1)

    /**
     * D22 (diseño r3 §A): cuántas páginas de la lista están de verdad a la vista. Sólo cambia con un reemplazo bueno de la
     * página 1 o con una página siguiente que se pegó: un «Actualizar» que falla no la toca. De aquí leen la píldora «Hay
     * ventas nuevas» y la regla «la automática sólo con la página 1».
     */
    val paginasCargadas: StateFlow<Int> = _paginasCargadas.asStateFlow()

    /**
     * D22 (diseño r3 §B y r4): una sola carga de la lista a la vez, sea la página 1 (de fondo, al entrar, jalar,
     * «Reintentar», buscar) o la siguiente. Quien llega espera su turno y hace SU consulta: nadie se une a la de otro.
     */
    private val cargaDeLaLista = Mutex()

    /**
     * La página 1 de [search] (la reemplaza al llegar), o la SIGUIENTE de lo que esté cargado al tomar el turno.
     *
     * D22 (diseño r4 §2): con [page] > 1 el número que se pidió no manda: dentro del turno se pide `currentPage + 1` de la
     * lista que hay en ese momento, si es de la misma consulta y hay más. Así una página 2 que esperaba mientras la página 1
     * se reemplazaba pide la 2 de la lista nueva, y la paginación nunca se traba.
     *
     * [enFondo]: la pidió la recarga automática (D22): un 403 no abre el PIN de gerente ni el aviso de permisos.
     */
    suspend fun fetchTransactions(
        page: Int = 1,
        search: String? = null,
        enFondo: Boolean = false,
    ): Result<Unit> {
        val venueId = secureStorage.venueId
            ?: return Result.failure(IllegalStateException("Sin sucursal activa"))
        val token = secureStorage.accessToken
            ?: return Result.failure(IllegalStateException("Sin sesión"))

        val consulta = consultaPara(search)
        return cargaDeLaLista.withLock { cargar(page, search, enFondo, venueId, token, consulta) }
    }

    private suspend fun cargar(
        pedida: Int,
        search: String?,
        enFondo: Boolean,
        venueId: String,
        token: String,
        consulta: ConsultaDeVentas,
    ): Result<Unit> {
        val page: Int
        var hasta: String? = null
        var despuesDe: String? = null // hz:db9d6bcf:D3: el id del último renglón (el SERVIDOR nuevo sigue desde él)
        var parte = 1 // qué página de [hasta] se pide
        var cuantos = pageSize
        if (pedida == 1) {
            page = 1
            // D22 (diseño r3 §A): `currentPage` y `hasMore` no cambian al EMPEZAR: sólo al reemplazar la lista con éxito.
            _isLoading.value = true
        } else {
            // La página siguiente de OTRA consulta no se pega a esta lista (D18); sin más, no hay nada que pedir.
            if (_consultaDeLaLista.value != consulta || !hasMore) return Result.success(Unit)
            // D3 (hz:85cc037f): lo que sigue se pide desde el último renglón a la vista (`dateTo` lo incluye), no por número de
            // página: si otra caja cobra en medio, el número se recorre, repite cobros y el POS se cerraba («Key … was already used»).
            hasta = _transactions.value.lastOrNull()?.createdAt ?: return Result.success(Unit)
            despuesDe = _transactions.value.last().id
            // Muchos con la misma hora («Subir ventas fuera de TPV» las pone todas al mediodía) van primero: se brincan las que ya están.
            cuantos = pageSize + 1 // el último vuelve a venir: así trae una página entera de nuevos
            parte = _transactions.value.count { it.createdAt == hasta } / cuantos + 1
            page = currentPage + 1
            _isLoadingMore.value = true
        }

        return try {
            val urlBuilder = StringBuilder(
                "$baseUrl/mobile/venues/$venueId/transactions?page=$parte&pageSize=$cuantos",
            )
            hasta?.let { urlBuilder.append("&dateTo=${URLEncoder.encode(it, "UTF-8")}") }
            // Codex r1 #4: un cobro nuevo con la misma hora recorría la cuenta por número de página. Con el id, el SERVIDOR
            // nuevo sigue justo después de este renglón (contesta `porCursor`); el viejo lo ignora y vale lo de arriba.
            despuesDe?.let { urlBuilder.append("&despuesDe=${URLEncoder.encode(it, "UTF-8")}") }
            if (!search.isNullOrBlank()) {
                urlBuilder.append("&search=${URLEncoder.encode(search, "UTF-8")}")
            }

            val request = Request.Builder()
                .url(urlBuilder.toString())
                .header("Authorization", "Bearer $token")
                .apply { if (enFondo) header(ForbiddenInterceptor.BACKGROUND_HEADER, "1") }
                .build()

            // D22: si se cancela (la automática al dejar de verse la pantalla), la petición se corta de verdad.
            val (responseCode, body) = client.leerCancelable(request)

            if (responseCode in 200..299 && body.isNotEmpty()) {
                val result = json.decodeFromString<TransactionsResponse>(body)
                if (page == 1) {
                    _transactions.value = result.data
                    _consultaDeLaLista.value = consulta
                    _falloDeCarga.value = null
                } else {
                    if (_consultaDeLaLista.value != consulta) return Result.success(Unit)
                    // El último renglón vuelve a venir (y los de su mismo instante): con un id repetido la pantalla truena.
                    _transactions.value = (_transactions.value + result.data).distinctBy { it.id }
                }
                currentPage = page
                hasMore = result.meta?.let { if (it.porCursor) it.total > result.data.size else parte < it.pageCount } ?: false
                _paginasCargadas.value = currentPage
                Log.d("📦", "✅ Loaded ${result.data.size} transactions (page $page)")
                Result.success(Unit)
            } else {
                Log.e("📦", "❌ Transactions fetch failed: $responseCode")
                // El servidor sí contestó, pero mal (D18).
                if (page == 1) _falloDeCarga.value = FalloDeLectura.SERVIDOR
                // D22: con su código, para que la recarga automática sepa si insistir (un 401/403 propio la detiene).
                Result.failure(LecturaFallida(FalloDeLectura.SERVIDOR, clases = listOf(ClaseDeFallo.deRespuesta(responseCode, body))))
            }
        } catch (e: CancellationException) {
            // Salir de la pantalla no es un fallo de lectura: no se anota (sería «el servidor falló» sin serlo).
            throw e
        } catch (e: Exception) {
            Log.e("📦", "❌ Transactions fetch error: ${e.message}")
            // Nadie contestó (sin red, DNS, tiempo agotado) o el cuerpo no se pudo leer (D18).
            if (page == 1) _falloDeCarga.value = FalloDeLectura.de(e)
            Result.failure(e)
        } finally {
            _isLoading.value = false
            _isLoadingMore.value = false
        }
    }

    suspend fun fetchTransactionDetail(paymentId: String): Transaction? =
        fetchTransactionDetail(paymentId, secureStorage.userId, secureStorage.venueId)

    /** Exchange links contain order ids; the transaction detail route requires a payment id. */
    suspend fun paymentIdForExchangeOrder(orderId: String, actorId: String?, venueId: String?): String? {
        if (actorId == null || venueId == null || !sameIdentity(actorId, venueId)) return null
        return try {
            val request = Request.Builder()
                .url("$baseUrl/mobile/venues/$venueId/orders/${URLEncoder.encode(orderId, "UTF-8")}")
                .conPagadosAlLlegar()
                .header(ForbiddenInterceptor.LOCAL_ERROR_HEADER, "1")
                .header(TokenRefreshAuthenticator.NO_AUTO_RETRY_HEADER, "1")
                .build()
            val (code, body) = leerComo(actorId, venueId, request) ?: return null
            if (!sameIdentity(actorId, venueId)) return null
            if (code == 403) throw SecurityException("orders:read")
            if (code !in 200..299) return null
            val order = json.decodeFromString<com.avoqado.pos.tables.data.OrderDetailResponse>(body).order ?: return null
            if (order.id != orderId) return null
            order.payments.firstOrNull { it.status == "COMPLETED" && it.id.isNotBlank() }?.id
                // Sólo SIN ningún pago se puede afirmar que no se cobró: PROCESSING o REFUNDED no lo prueban (Codex f4-r2).
                ?: if (order.payments.isEmpty()) throw ExchangeOrderNotCharged(cancelled = order.status == "CANCELLED") else null
        } catch (e: CancellationException) { throw e }
        catch (e: SecurityException) { throw e }
        catch (e: ExchangeOrderNotCharged) { throw e }
        catch (_: Exception) { null }
    }

    suspend fun fetchTransactionDetail(paymentId: String, actorId: String?, venueId: String?): Transaction? =
        leerDetalle(paymentId, actorId, venueId).transaccion

    /**
     * D3: el motivo viaja con ESTA lectura. «Sin conexión» sólo se dice si nadie contestó: un 403/404 sí es respuesta, y la
     * bandera del aparato puede seguir vieja, porque sólo la borra una respuesta exitosa (Codex r1 #2, r2 #1).
     */
    suspend fun leerDetalle(paymentId: String, actorId: String?, venueId: String?): LecturaDeDetalle {
        if (actorId == null || venueId == null || !sameIdentity(actorId, venueId)) return LecturaDeDetalle(null)
        return try {
            val request = Request.Builder()
                .url("$baseUrl/mobile/venues/$venueId/transactions/$paymentId")
                .header(ForbiddenInterceptor.LOCAL_ERROR_HEADER, "1")
                .header(TokenRefreshAuthenticator.NO_AUTO_RETRY_HEADER, "1")
                .build()
            val (responseCode, body) = leerComo(actorId, venueId, request) ?: return LecturaDeDetalle(null)
            if (!sameIdentity(actorId, venueId)) return LecturaDeDetalle(null)
            if (responseCode in 200..299 && body.isNotEmpty()) {
                LecturaDeDetalle(json.decodeFromString<TransactionDetailResponse>(body).transaction?.takeIf { it.id == paymentId })
            } else {
                Log.e("📦", "Transaction detail fetch failed: $responseCode")
                LecturaDeDetalle(null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("📦", "Transaction detail fetch error: ${e.message}")
            // Un 5xx al renovar la sesión también llega como IOException, pero ahí el servidor sí contestó (Codex r2 #2).
            val servidorContesto = e is com.avoqado.pos.core.data.network.SesionSinRenovar && e.motivo.startsWith("servidor:")
            LecturaDeDetalle(null, sinRespuesta = e is java.io.IOException && !servidorContesto)
        }
    }

    /**
     * La liga del recibo digital de una venta ya cobrada, para dibujar el QR al REIMPRIMIR.
     *
     * 🔴 Con TOPE DE 5 s propio: esto cuelga de una impresión que debe salir igual si el servidor
     * tarda. Sin el tope, un backend lento retrasaría el papel — y el papel es lo que el cajero
     * tiene enfrente con el cliente esperando.
     *
     * Nunca lanza: devuelve cuál de los tres desenlaces ocurrió para que la pantalla pueda decir
     * la verdad (sin red ≠ el servidor falló).
     */
    suspend fun fetchReceiptLink(paymentId: String): ResultadoLigaRecibo {
        val venueId = secureStorage.venueId ?: return ResultadoLigaRecibo.FalloDelServidor(0)
        val token = secureStorage.accessToken ?: return ResultadoLigaRecibo.FalloDelServidor(0)

        val url = "${ApiConstants.BASE_URL}/mobile/venues/$venueId/payments/$paymentId/receipt"
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .build()

        val acotado = client.newBuilder()
            .callTimeout(5, TimeUnit.SECONDS)
            .build()

        return try {
            val (responseCode, body) = withContext(Dispatchers.IO) {
                val response = acotado.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

            if (responseCode in 200..299 && body.isNotEmpty()) {
                val liga = json.decodeFromString<ReceiptLinkResponse>(body).receipt
                if (liga != null && liga.receiptUrl.isNotBlank()) {
                    ResultadoLigaRecibo.Obtenida(liga)
                } else {
                    // 200 con cuerpo inservible: el servidor SÍ respondió, así que no es falta de red.
                    Log.e("🧾", "❌ Liga del recibo vacía para $paymentId")
                    ResultadoLigaRecibo.FalloDelServidor(responseCode)
                }
            } else {
                Log.e("🧾", "❌ Liga del recibo: HTTP $responseCode")
                ResultadoLigaRecibo.FalloDelServidor(responseCode)
            }
        } catch (e: java.io.IOException) {
            // IOException cubre sin red, DNS y el timeout de arriba: nunca se llegó al servidor.
            Log.e("🧾", "❌ Liga del recibo sin conexión: ${e.message}")
            ResultadoLigaRecibo.SinRed
        } catch (e: Exception) {
            Log.e("🧾", "❌ Liga del recibo ilegible: ${e.message}")
            ResultadoLigaRecibo.FalloDelServidor(0)
        }
    }

    suspend fun assignCustomer(pending: PendingCustomerAssignment): Result<Unit> {
        if (!sameIdentity(pending.actorId, pending.venueId)) return Result.failure(IllegalStateException("La sesión o la sucursal cambió. Abre de nuevo esta venta."))
        val token = secureStorage.accessToken
            ?: return Result.failure(IllegalStateException("Inicia sesión para asignar un cliente"))
        return try {
            val request = Request.Builder()
                .url("$baseUrl/mobile/venues/${pending.venueId}/transactions/${pending.paymentId}/customer")
                .header("Authorization", "Bearer $token")
                .header(ForbiddenInterceptor.LOCAL_ERROR_HEADER, "1")
                .header(TokenRefreshAuthenticator.NO_AUTO_RETRY_HEADER, "1")
                .post(soloUnEnvio(buildJsonObject { put("customerId", pending.customerId) }.toString().toRequestBody("application/json".toMediaType())))
                .build()
            val scopedClient = scopedCustomerClient(pending.actorId, pending.venueId, token, isRead = false)
            withContext(Dispatchers.IO) {
                scopedClient.newCall(request).execute().use { response ->
                    if (response.isSuccessful) Result.success(Unit)
                    else {
                        val message = runCatching {
                            (json.parseToJsonElement(response.body?.string().orEmpty()) as? JsonObject)
                                ?.get("message")?.jsonPrimitive?.content
                        }.getOrNull()
                        Result.failure(IllegalStateException(when (response.code) {
                            401 -> "Tu sesión necesita renovarse. Abre de nuevo esta venta e inténtalo de nuevo."
                            403 -> "No tienes permiso para asignar un cliente a esta venta"
                            404 -> "Esta venta o el cliente ya no están disponibles"
                            409 -> ServerErrorText.humanize(message, "La venta cambió y ya no permite esta asignación. Vuelve a abrirla.")
                            else -> "No se pudo confirmar la asignación. Revisa la conexión y reintenta."
                        }))
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** OkHttp repite un POST ante «503 Retry-After: 0» aunque no reintente conexiones; un cuerpo de un solo envío lo impide. */
    private fun soloUnEnvio(cuerpo: RequestBody): RequestBody = object : RequestBody() {
        override fun contentType() = cuerpo.contentType()
        override fun contentLength() = cuerpo.contentLength()
        override fun writeTo(sink: okio.BufferedSink) = cuerpo.writeTo(sink)
        override fun isOneShot() = true
    }

    private fun sameIdentity(actorId: String, venueId: String): Boolean =
        secureStorage.userId == actorId && secureStorage.venueId == venueId

    /**
     * GET con la credencial de [actorId]. La sesión del POS dura 10 min (D9, 28-oct): el autenticador de la app la renueva
     * pero no reenvía (NO_AUTO_RETRY). Se repite UNA vez con la nueva, y sólo si sigue siendo la misma persona en la misma
     * sucursal. Sin token, null.
     */
    private suspend fun leerComo(actorId: String, venueId: String, request: Request): Pair<Int, String>? {
        // D4: la repetición es de la MISMA sesión, no sólo de la misma persona: si salió y volvió a entrar, ya es otra.
        val (sello, primero) = secureStorage.selloYAccess()
        var token = primero ?: return null
        for (intento in 0..1) {
            val (code, body) = withContext(Dispatchers.IO) {
                scopedCustomerClient(actorId, venueId, token, isRead = true, sello = sello).newCall(request).execute().use {
                    it.code to it.body?.string().orEmpty()
                }
            }
            val renovado = secureStorage.accessSiSigue(sello)
            if (code != 401 || intento == 1 || renovado == null || renovado == token || !sameIdentity(actorId, venueId)) {
                return code to body
            }
            token = renovado
        }
        return null
    }

    /**
     * GET y POST históricos comparten autoridad: sin PIN, replay ni salto a otro origen. El POST tampoco renueva la sesión;
     * el GET sí la deja renovar (D9) y [leerComo] decide si repite.
     * Una conexión guardada que el servidor ya cerró tumbaba el detalle (D3, 23-oct): el GET puede
     * reintentar (leer dos veces no cambia nada); el POST no reintenta y por eso usa una conexión nueva.
     */
    private fun scopedCustomerClient(actorId: String, venueId: String, token: String, isRead: Boolean, sello: Long? = null): OkHttpClient =
        client.newBuilder()
            .apply { if (!isRead) authenticator(Authenticator.NONE) }
            .retryOnConnectionFailure(isRead)
            .apply { if (!isRead) connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS)) }
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(20, TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                check(sameIdentity(actorId, venueId)) { "La sesión o la sucursal cambió. Abre de nuevo esta venta." }
                // D4 (Codex código r3 #4): la lectura es de SU sesión hasta el momento de salir; si mientras pasaba a IO la
                // misma persona salió y volvió a entrar, ya es otra sesión y no sale.
                check(sello == null || secureStorage.siSigueLaGeneracion(sello)) { "La sesión cambió. Abre de nuevo esta venta." }
                chain.proceed(chain.request().newBuilder().header("Authorization", "Bearer $token").build())
            }.build()

    fun canLoadMore(): Boolean = hasMore && !_isLoadingMore.value

    fun getNextPage(): Int = currentPage + 1

    fun clearCache() {
        _transactions.value = emptyList()
        _consultaDeLaLista.value = null
        _falloDeCarga.value = null
        currentPage = 1
        hasMore = true
        _paginasCargadas.value = 1
    }
}
