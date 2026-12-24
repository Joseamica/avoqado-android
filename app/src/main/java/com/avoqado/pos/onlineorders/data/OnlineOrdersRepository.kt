package com.avoqado.pos.onlineorders.data

import android.util.Log
import com.avoqado.pos.BuildConfig
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.conPagadosAlLlegar
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.data.network.cancelarPorAbandono
import com.avoqado.pos.core.data.network.conSello
import com.avoqado.pos.onlineorders.domain.AccionResultado
import com.avoqado.pos.onlineorders.domain.BeneficioDelFolio
import com.avoqado.pos.onlineorders.domain.ClienteDelFolio
import com.avoqado.pos.onlineorders.domain.ComandaPorImprimir
import com.avoqado.pos.onlineorders.domain.ConfirmacionDeComanda
import com.avoqado.pos.onlineorders.domain.ConteosPorPagar
import com.avoqado.pos.onlineorders.domain.CursoresPorPagar
import com.avoqado.pos.onlineorders.domain.DesenlaceDeGuardado
import com.avoqado.pos.onlineorders.domain.GuardadoParaCaja
import com.avoqado.pos.onlineorders.domain.RenglonDeGuardado
import com.avoqado.pos.onlineorders.domain.ResultadoCancelarGuardado
import com.avoqado.pos.onlineorders.domain.ResultadoYaLlego
import com.avoqado.pos.onlineorders.domain.ResultadoYaLlegoPagado
import com.avoqado.pos.onlineorders.domain.HuellaDeFolio
import com.avoqado.pos.onlineorders.domain.Inbox
import com.avoqado.pos.onlineorders.domain.ListaPorPagar
import com.avoqado.pos.onlineorders.domain.ListaPorCobrar
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.OnlineOrderItem
import com.avoqado.pos.onlineorders.domain.OnlineOrderModifier
import com.avoqado.pos.onlineorders.domain.OnlineOrderStatus
import com.avoqado.pos.onlineorders.domain.PedidoPorCobrar
import com.avoqado.pos.onlineorders.domain.SaldoDelPedido
import com.avoqado.pos.onlineorders.domain.PrecioDeRenglon
import com.avoqado.pos.onlineorders.domain.ReclamoDeImpresion
import com.avoqado.pos.onlineorders.domain.SalidaDeClase
import com.avoqado.pos.onlineorders.domain.TarjetaPorAbrir
import com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea
import com.avoqado.pos.onlineorders.presentation.ocultosQueSiguen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.math.BigDecimal
import java.net.URLEncoder
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "🛎 PedidosEnLinea-Repo"

/**
 * Un «no» del servidor ya leído: [status] HTTP, [codigo] del cuerpo y, si es un 409 de estado, el estado en que quedó el pedido.
 * [marcado] (D661 · R2-2): ese 409 trae una marca de cierre (`notPickedUpAt`, `refundRequestedAt` o `refundedAt`, task-4-report), o es
 * el código propio de un pedido cerrado sin entregar (Ruling 71, [PEDIDO_CERRADO_SIN_ENTREGAR]).
 */
private class Rechazo(
    val status: Int, val codigo: String?, val mensaje: String, val estadoActual: OnlineOrderStatus?, val marcado: Boolean = false,
    /** El `message` del SERVIDOR (no su `error`, que en un 4xx suele ser sólo «Bad Request»). */
    val mensajeDelServidor: String? = null,
)

/** D661 · R2-2: las marcas de cierre de un pedido en línea (task-4-report, «Contract»): ISO o null; un SERVIDOR viejo no las manda. */
private val MARCAS_DE_CIERRE = listOf("notPickedUpAt", "refundRequestedAt", "refundedAt")

/**
 * D661 · Ruling 71: el código con que el SERVIDOR rechaza una acción sobre un pedido devuelto, devolviéndose o «No lo recogió» (en vez de
 * `ORDER_STATE_CHANGED`, para que las apps viejas no lo lean como «Hecho»). Mismo cuerpo: el estado y las tres marcas.
 */
private const val PEDIDO_CERRADO_SIN_ENTREGAR = "ORDER_CLOSED_NOT_DELIVERED"

/**
 * Pedidos en línea (la tienda web del negocio) contra `/mobile/venues/:v/online-orders`. Mismo molde que `KDSRepository`.
 * `:orderId` de las rutas es `Order.id` (el `orderId` de la bandeja), nunca `onlineOrderId`.
 * Aceptar/rechazar/listo/entregado/cancelar/pausar son sólo en línea: sin red salen como [AccionResultado.SinConexion] y NO se encolan.
 */
@Singleton
class OnlineOrdersRepository @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
    private val cache: PayloadCache,
) {

    /** Los tests de JVM apuntan a MockWebServer con `avoqado.test.baseUrl`. 🔴 Sólo en DEBUG: estas peticiones llevan el `Bearer`. */
    private fun ruta(venueId: String, resto: String): String {
        val base = (if (BuildConfig.DEBUG) System.getProperty("avoqado.test.baseUrl") else null) ?: ApiConstants.BASE_URL
        return "$base/mobile/venues/$venueId/$resto"
    }

    private fun sesion(): Pair<String, String>? {
        val venueId = secureStorage.venueId ?: return null
        val token = secureStorage.accessToken ?: return null
        return venueId to token
    }

    /**
     * El saldo se lee al tocar «Cobrar», con el cliente esperando: en la ruta del dinero se rinde rápido (5 s conectar, 8 s en
     * total; regla offline-first 2.5) y sin red se cobra el último saldo de la bandeja. Con los 30 s del cliente compartido el
     * cajero esperaba medio minuto con el WiFi «conectado sin datos». Comparte el pool de conexiones (`newBuilder`).
     */
    private val clienteDelCobro: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    private fun sinSesion(): Result<Nothing> = Result.failure(IllegalStateException("Sin sesión o sin sucursal"))

    /** El cuerpo si fue 2xx; si no, [Rechazo] como excepción interna; sin red, la `IOException` tal cual. */
    private class RechazoException(val rechazo: Rechazo) : Exception(rechazo.mensaje)

    private suspend fun ejecutar(request: Request, cliente: OkHttpClient = client): Result<String> = try {
        val (code, body) = withContext(Dispatchers.IO) {
            cliente.newCall(request).execute().use { it.code to it.body?.string().orEmpty() }
        }
        if (code in 200..299) Result.success(body) else Result.failure(RechazoException(leerRechazo(code, body)))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /**
     * R103: como [ejecutar], pero la llamada se CANCELA de verdad si la corrutina se cancela (`execute()` dentro de `withContext` seguiría
     * bloqueado hasta su plazo, con el candado de la página 1 tomado). Lo que llega después de cancelar se ignora.
     */
    private suspend fun ejecutarCancelable(request: Request, cliente: OkHttpClient = client): Result<String> = try {
        val (code, body) = kotlinx.coroutines.suspendCancellableCoroutine<Pair<Int, String>> { cont ->
            val call = cliente.newCall(request)
            cont.invokeOnCancellation { call.cancelarPorAbandono(it) }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: IOException) {
                    if (cont.isActive) cont.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val leida = runCatching { response.use { it.code to it.body?.string().orEmpty() } }
                    if (cont.isActive) cont.resumeWith(leida)
                }
            })
        }
        if (code in 200..299) Result.success(body) else Result.failure(RechazoException(leerRechazo(code, body)))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    private fun leerRechazo(code: Int, body: String): Rechazo {
        val json = runCatching { JSONObject(body) }.getOrNull()
        val codigo = json?.textoONulo("code")
        val crudo = json?.textoONulo("error") ?: json?.textoONulo("message") ?: "Error del servidor ($code)"
        // hz:b81d3c03:D2: el 403 del permiso trae `error: "Forbidden"` y `message: "Permission '…' required"`; se dice en español y con
        // la acción, no el inglés crudo. Sólo el 403: los demás rechazos conservan su texto.
        val mensaje = if (code == 403) ServerErrorText.humanize(json?.textoONulo("message") ?: crudo) else crudo
        val deEstado = code == 409 && codigo == "ORDER_STATE_CHANGED"
        val estado = if (deEstado) OnlineOrderStatus.from(json.textoONulo("status")) else null
        val marcado = (code == 409 && codigo == PEDIDO_CERRADO_SIN_ENTREGAR) ||
            (deEstado && MARCAS_DE_CIERRE.any { json.textoONulo(it) != null })
        return Rechazo(code, codigo, mensaje, estado, marcado, json?.textoONulo("message"))
    }

    private fun JSONObject.textoONulo(k: String): String? =
        if (isNull(k)) null else optString(k).takeIf { it.isNotBlank() }

    private fun get(
        url: String, token: String, fondo: Boolean = false, bandeja: Boolean = false, rapida: Boolean = false, latido: Boolean = false,
        avisaTarjetas: Boolean = false, alLlegar: Boolean = false,
    ): Request =
        Request.Builder().url(url).header("Authorization", "Bearer $token").apply {
            if (alLlegar) {
                conPagadosAlLlegar()
                header(SALIDA_HEADER, "1")
            }
            if (fondo) header(ForbiddenInterceptor.BACKGROUND_HEADER, "1")
            if (bandeja) header(TRAY_HEADER, "1")
            if (latido) header(TO_PAY_HEADER, "1")
            if (avisaTarjetas) header(CARD_ALERT_HEADER, "1")
            // La ruta del dinero no espera un PIN dentro de su plazo corto: el 403 vuelve como respuesta, no como `IOException`.
            if (rapida) header(ForbiddenInterceptor.FAIL_FAST_HEADER, "1")
        }.get().build()

    private fun post(
        url: String, token: String, cuerpo: JSONObject? = null, deviceId: String? = null, errorLocal: Boolean = true,
        avisaTarjetas: Boolean = false,
        /** Permisos 4e-1 (hz:1c2e2347:D7): con el PIN de un gerente, la petición sólo sale con la sesión que lo pidió ([conSello]). */
        sello: Long? = null,
    ): Request =
        Request.Builder().url(url).header("Authorization", "Bearer $token").conSello(sello).apply {
            // La pantalla explica su propio error; sólo «pausar» deja pasar el 403 `overridable` para pedir el PIN del gerente.
            if (errorLocal) header(ForbiddenInterceptor.LOCAL_ERROR_HEADER, "1")
            if (deviceId != null) header(DEVICE_HEADER, deviceId)
            if (avisaTarjetas) header(CARD_ALERT_HEADER, "1")
        }.post((cuerpo ?: JSONObject()).toString().toRequestBody("application/json".toMediaType())).build()

    // MARK: - Bandeja

    /**
     * [status]: `pending` | `active` | `done` | `all`. [comoBandeja] = la app a la vista (manda la cabecera que mantiene abierta
     * la tienda, R13): la Bandeja visible y, desde D662, el compás del vigilante en cualquier pantalla; nunca WINDOWS minimizada. La cabecera de fondo va SIEMPRE: un 403 no abre el PIN cada 10 s.
     * `pending` y `active` salen de los conteos exactos que el servidor manda en toda respuesta.
     */
    suspend fun inbox(status: String, comoBandeja: Boolean, cursor: String? = null): Result<Inbox> {
        val (venueId, token) = sesion() ?: return sinSesion()
        val consulta = listOfNotNull(
            "status=" + URLEncoder.encode(status, "UTF-8"),
            cursor?.let { "cursor=" + URLEncoder.encode(it, "UTF-8") },
        ).joinToString("&")
        val request = get(ruta(venueId, "online-orders/inbox?$consulta"), token, fondo = true, bandeja = comoBandeja)
        return ejecutar(request).mapCatching { parseInbox(JSONObject(it).getJSONObject("data")) }
            .onFailure { Log.d(TAG, "Bandeja no leída: ${it.message}") }
    }

    private fun parseInbox(data: JSONObject): Inbox {
        val counts = data.optJSONObject("counts")
        val lista = data.optJSONArray("orders")
        return Inbox(
            serverTime = Instant.parse(data.getString("serverTime")),
            pending = counts?.optInt("pending") ?: 0,
            active = counts?.optInt("active") ?: 0,
            done = counts?.optInt("done") ?: 0,
            // Un renglón dañado se salta y se registra: no tumba la bandeja (el vigilante dejaría de sonar por un pedido real).
            orders = (0 until (lista?.length() ?: 0)).mapNotNull { i ->
                runCatching { parseOrder(lista!!.getJSONObject(i)) }
                    .onFailure { Log.w(TAG, "Pedido #$i de la bandeja ignorado por malformado: ${it.message}") }
                    .getOrNull()
            },
            // «Tienda apagada» = nunca encendida (`DISABLED`). Pausada, fuera de horario o sin aparato siguen siendo tienda viva.
            storeOff = data.optJSONObject("store")?.textoONulo("status") == "DISABLED",
            truncated = data.optBoolean("truncated", false),
            nextCursor = data.textoONulo("nextCursor"),
            // Codex p2-r7 #3: sin `store` (el SERVIDOR no pudo leer el estado) no se sabe: null, y la caja conserva lo último.
            autoPaused = data.optJSONObject("store")?.let { it.textoONulo("autoPausedAt") != null },
        )
    }

    private fun parseOrder(o: JSONObject): OnlineOrder {
        val items = o.optJSONArray("items")
        return OnlineOrder(
            orderId = o.getString("orderId"),
            onlineOrderId = o.getString("onlineOrderId"),
            orderNumber = o.optString("orderNumber"),
            status = OnlineOrderStatus.from(o.textoONulo("status")),
            paymentMode = o.optString("paymentMode"),
            paymentStatus = o.optString("paymentStatus"),
            customerName = o.textoONulo("customerName"),
            customerPhone = o.textoONulo("customerPhone"),
            note = o.textoONulo("note"),
            createdAt = Instant.parse(o.getString("createdAt")),
            acceptDeadlineAt = o.textoONulo("acceptDeadlineAt")?.let(Instant::parse),
            estimatedReadyAt = o.textoONulo("estimatedReadyAt")?.let(Instant::parse),
            totalCents = pesosACentavos(o, "total"),
            remainingCents = pesosACentavos(o, "remaining"),
            needsPrint = o.optBoolean("needsPrint", false),
            items = (0 until (items?.length() ?: 0)).map { parseItem(items!!.getJSONObject(it)) },
            cardStatus = o.textoONulo("cardStatus"),
            cardChargeStatus = o.optJSONObject("card")?.textoONulo("status"),
            rejectReason = o.textoONulo("rejectReason"),
            requiresAcceptance = if (o.isNull("requiresAcceptance")) null else o.optBoolean("requiresAcceptance"),
            channel = o.textoONulo("channel"),
            // R67, opcional: una fecha rota no tumba el folio (se queda sin hora, como con un SERVIDOR viejo).
            paidAt = o.textoONulo("paidAt")?.let { runCatching { Instant.parse(it) }.getOrNull() },
            // Parte 2 (S14), opcionales: un dato roto se salta, nunca tumba el folio (como con un SERVIDOR viejo).
            cliente = o.optJSONObject("cliente")?.let { c ->
                val id = c.textoONulo("id")
                val nombre = c.textoONulo("nombre")
                if (id != null && nombre != null) ClienteDelFolio(id, nombre) else null
            },
            beneficios = o.optJSONArray("beneficios")?.let { lista ->
                (0 until lista.length()).mapNotNull { i ->
                    runCatching {
                        val b = lista.getJSONObject(i)
                        BeneficioDelFolio(b.textoONulo("nombre")!!, pesosACentavos(b, "monto"))
                    }.getOrNull()
                }
            }.orEmpty(),
            beneficiosTotal = o.optInt("beneficiosTotal", 0),
            // D661 · R2-2, opcionales: ausentes con un SERVIDOR viejo. Ronda 3: una fecha PRESENTE pero ilegible cuenta como presente (la
            // marca existe; leerla como ausente devolvía «Entregado» a un pedido devuelto).
            notPickedUpAt = instanteONulo(o, "notPickedUpAt"),
            refundRequestedAt = instanteONulo(o, "refundRequestedAt"),
            refundedAt = instanteONulo(o, "refundedAt"),
            esDeSalida = o.optBoolean("esDeSalida", false),
            salida = salidaDe(o),
        )
    }

    private fun instanteONulo(o: JSONObject, k: String): Instant? =
        o.textoONulo(k)?.let { runCatching { Instant.parse(it) }.getOrElse { Instant.EPOCH } }

    /**
     * hz:a5bfc2b4:D1: la `salida` de un folio, de un guardado o de un «Ya llegó». Sin una hora que se entienda se queda como si no la
     * trajera: nunca esconde el renglón.
     */
    private fun salidaDe(o: JSONObject): SalidaDeClase? {
        val s = o.optJSONObject("salida") ?: return null
        fun instante(k: String) = s.textoONulo(k)?.let { runCatching { Instant.parse(it) }.getOrNull() }
        return instante("hora")?.let { SalidaDeClase(it, s.textoONulo("clase"), instante("sale"), instante("prepararA")) }
    }

    private fun parseItem(i: JSONObject): OnlineOrderItem {
        val mods = i.optJSONArray("modifiers")
        return OnlineOrderItem(
            productId = i.textoONulo("productId"),
            categoryId = i.textoONulo("categoryId"),
            name = i.optString("name"),
            quantity = i.optInt("quantity", 1),
            note = i.textoONulo("note"),
            modifiers = (0 until (mods?.length() ?: 0)).map {
                val m = mods!!.getJSONObject(it)
                OnlineOrderModifier(m.optString("name"), m.optInt("quantity", 1))
            },
            creditPackId = i.textoONulo("creditPackId"),
        )
    }

    /** Pesos del servidor (número JSON de 2 decimales) a centavos enteros, con decimal exacto: nunca `Double * 100`. */
    private fun pesosACentavos(o: JSONObject, campo: String): Long {
        if (o.isNull(campo) || !o.has(campo)) return 0L
        // `opt` devuelve Int/Long/Double/BigDecimal según el JSON; su `toString()` es el literal decimal más corto que lo representa.
        return BigDecimal(o.get(campo).toString()).movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).toLong()
    }

    // MARK: - Acciones (sólo en línea; no se encolan)
    // Permisos 4e-1 (hz:1c2e2347:D7): [autorizacion] es el token del PIN del gerente atado a ESE pedido y ESA acción
    // ([LlavesDeAutorizacion.deFolio]); sin él, el cuerpo de siempre. [sello]: la sesión que pidió el PIN (si entra otra, no sale).

    suspend fun accept(orderId: String, minutes: Int, autorizacion: String? = null, sello: Long? = null): AccionResultado =
        accion("$orderId/accept", OnlineOrderStatus.ACCEPTED, JSONObject().put("estimatedMinutes", minutes), autorizacion, sello) {
            it in ESTADOS_DE_ACEPTADO
        }

    suspend fun reject(orderId: String, reason: String, note: String?, autorizacion: String? = null, sello: Long? = null): AccionResultado {
        val cuerpo = JSONObject().put("reason", reason)
        note?.trim()?.takeIf { it.isNotEmpty() }?.let { cuerpo.put("note", it) }
        return accion("$orderId/reject", OnlineOrderStatus.REJECTED, cuerpo, autorizacion, sello)
    }

    suspend fun ready(orderId: String, autorizacion: String? = null, sello: Long? = null): AccionResultado =
        accion("$orderId/ready", OnlineOrderStatus.READY, autorizacion = autorizacion, sello = sello)

    suspend fun delivered(orderId: String, autorizacion: String? = null, sello: Long? = null): AccionResultado =
        accion("$orderId/delivered", OnlineOrderStatus.COMPLETED, autorizacion = autorizacion, sello = sello)

    /**
     * hz:a5bfc2b4:D1: manda a preparar ya uno pagado que esperaba la hora de su salida. Si se devolvió completo, el SERVIDOR lo cierra sin
     * prepararlo (2xx con `refundedAt`): se dice, nunca es «se está preparando».
     */
    suspend fun prepararYa(orderId: String, autorizacion: String? = null, sello: Long? = null): AccionResultado = accion(
        "$orderId/preparar-ya", OnlineOrderStatus.ACCEPTED, autorizacion = autorizacion, sello = sello,
        siSeDevolvio = TextosPedidosEnLinea.DEVUELTO_NO_SE_PREPARA,
    )

    suspend fun cancel(orderId: String, autorizacion: String? = null, sello: Long? = null): AccionResultado =
        accion("$orderId/cancel", OnlineOrderStatus.CANCELLED_BY_STAFF, autorizacion = autorizacion, sello = sello) { it.name.startsWith("CANCELLED") }

    /** [minutes] 15/30/60, o `null` para reanudar. Sin permiso `online-orders:pause` el 403 `overridable` pide el PIN del gerente. */
    suspend fun pause(minutes: Int?): AccionResultado {
        val (venueId, token) = sesion() ?: return AccionResultado.Error("Sin sesión o sin sucursal")
        val cuerpo = JSONObject().put("minutes", minutes ?: JSONObject.NULL)
        val r = ejecutar(post(ruta(venueId, "online-orders/pause"), token, cuerpo, errorLocal = false))
        // D662: «Reanudar» con la pausa del gerente (Configuración) puesta no reabre la tienda: se dice, no «reanudados».
        val sigueLaDelGerente = minutes == null &&
            r.getOrNull()?.let { runCatching { JSONObject(it).optJSONObject("data")?.optBoolean("manualPause") == true }.getOrDefault(false) } == true
        if (sigueLaDelGerente) return AccionResultado.Error(TextosPedidosEnLinea.SIGUE_PAUSA_DEL_GERENTE)
        return resultado(r, quiso = null)
    }

    /**
     * [quiso]: el estado al que llevaba la acción. Un 409 `ORDER_STATE_CHANGED` que ya está ahí cuenta como hecho (OP-D6).
     * [esDeLaAccion]: los estados en que un reenvío con el mismo PIN (`aplicadoAqui`) sí es «hecho».
     * [siSeDevolvio] (hz:a5bfc2b4:D1): lo que se dice si el 2xx trae `refundedAt`; sin él, no se mira.
     */
    private suspend fun accion(
        resto: String,
        quiso: OnlineOrderStatus,
        cuerpo: JSONObject? = null,
        autorizacion: String? = null,
        sello: Long? = null,
        siSeDevolvio: String? = null,
        esDeLaAccion: (OnlineOrderStatus) -> Boolean = { it == quiso },
    ): AccionResultado {
        val (venueId, token) = sesion() ?: return AccionResultado.Error("Sin sesión o sin sucursal")
        val conPin = autorizacion?.let { (cuerpo ?: JSONObject()).put("autorizacion", it) } ?: cuerpo
        val r = ejecutar(post(ruta(venueId, "online-orders/$resto"), token, conPin, sello = sello))
        val rechazo = (r.exceptionOrNull() as? RechazoException)?.rechazo
        r.onSuccess { texto ->
            val data = runCatching { JSONObject(texto).getJSONObject("data") }.getOrNull()
            // Permisos 4e-1 (hz:1c2e2347:D7): con PIN, un 2xx que no se lee no dice si se aplicó: como sin respuesta (el PIN se conserva).
            // Sin PIN, lo de hoy: todo 2xx es hecho.
            if (data == null) return if (autorizacion != null) AccionResultado.SinConexion else AccionResultado.Hecho
            if (siSeDevolvio != null && data.textoONulo("refundedAt") != null) return AccionResultado.Error(siSeDevolvio)
            // Permisos 4e-1: el reenvío con el MISMO PIN que ya lo había hecho trae el estado de HOY (como `siguioOtroEstado` de la TPV): si
            // ya no es el de la acción (otra caja lo entregó o lo canceló después), no es «hecho».
            val estado = data.textoONulo("status")?.let(OnlineOrderStatus::from)
            // Permisos 4e-1 (hz:1c2e2347:D7): con PIN, un `data` sin estado legible tampoco dice si se aplicó: el PIN se conserva (Codex código r1 #1).
            // Permisos 4e-1 (hz:1c2e2347:D7): `from` da UNKNOWN (nunca null) para un estado que la app no conoce: con PIN tampoco dice si se aplicó (Codex código r2 #1).
            if ((estado == null || estado == OnlineOrderStatus.UNKNOWN) && autorizacion != null) return AccionResultado.SinConexion
            return if (estado != null && data.optBoolean("aplicadoAqui", false) && !esDeLaAccion(estado)) {
                AccionResultado.YaNoDisponible(estado)
            } else {
                AccionResultado.Hecho
            }
        }
        return when {
            rechazo != null && rechazo.status == 403 && rechazo.codigo == AUTORIZACION_NO_SIRVE -> AccionResultado.PinNoSirve(rechazo.mensaje)
            // Permisos 4e-1: un 502/503/504 no dice si se aplicó (como ya hacen «Ya llegó» y cancelar guardado), con o sin PIN.
            rechazo != null && rechazo.status in 502..504 -> AccionResultado.SinConexion
            // Permisos 4e-1: con PIN, TODO desenlace desconocido conserva el PIN; un 4xx es definitivo. Sin PIN, lo de hoy.
            autorizacion != null && (rechazo == null || rechazo.desconocido()) -> AccionResultado.SinConexion
            else -> resultado(r, quiso)
        }
    }

    /** Permisos 4e-1 (hz:1c2e2347:D7): no dice si la petición se aplicó (tiempo agotado, demasiadas peticiones o un 5xx). */
    private fun Rechazo.desconocido(): Boolean = status == 408 || status == 429 || status >= 500

    private fun resultado(r: Result<String>, quiso: OnlineOrderStatus?): AccionResultado {
        r.onSuccess { return AccionResultado.Hecho }
        val e = r.exceptionOrNull()
        if (e is RechazoException) {
            val estado = e.rechazo.estadoActual
            return when {
                e.rechazo.status == 409 && e.rechazo.codigo == "ONLINE_ORDER_CONFIRMING_PAYMENT" -> AccionResultado.ConfirmandoPago(e.rechazo.mensaje)
                // D661 · R2-2 (Ruling 36) y Ruling 71 (`ORDER_CLOSED_NOT_DELIVERED`): devuelto, devolviéndose o «No lo recogió»: nunca es
                // «hecho» aunque diga COMPLETED (no se entrega). Se dice lo del SERVIDOR, la tarjeta se queda y la pantalla relee.
                e.rechazo.marcado -> AccionResultado.Error(e.rechazo.mensaje)
                estado == null -> AccionResultado.Error(e.rechazo.mensaje).apply { sinSaber = e.rechazo.desconocido() || e.rechazo.status == 403 }
                estado == quiso -> AccionResultado.Hecho
                else -> AccionResultado.YaNoDisponible(estado)
            }
        }
        // Sin red (IOException) o cualquier fallo de transporte: texto neutro en la pantalla, nunca error rojo.
        return if (e is IOException) AccionResultado.SinConexion else AccionResultado.Error(e?.message ?: "Error").apply { sinSaber = true }
    }

    // MARK: - «Se prepara al llegar»: Ya llegó y cancelar (nunca se encolan; el cliente es el del cobro, 5 s / 8 s)

    /**
     * El SERVIDOR contesta 200 con un `outcome` para todo desenlace. Cualquier fallo sin respuesta clara (red, tiempo, 5xx, cuerpo
     * ilegible) es [ResultadoYaLlego.SinRespuesta]: puede haber llegado, y otro «Ya llegó» del mismo `guardadoId` es seguro (el SERVIDOR
     * es idempotente: si ya se convirtió contesta `YA_LLEGO` con el folio y su estado).
     * [totalAceptado] va con el texto `ahora` tal como llegó.
     */
    suspend fun yaLlego(
        guardadoId: String,
        totalAceptado: String? = null,
        quitarBeneficios: List<String>? = null,
        autorizacion: String? = null,
        sello: Long? = null,
    ): ResultadoYaLlego {
        val (venueId, token) = sesion() ?: return ResultadoYaLlego.SinRespuesta
        val cuerpo = JSONObject().apply {
            if (totalAceptado != null) put("totalAceptado", totalAceptado)
            if (quitarBeneficios != null) put("quitarBeneficios", org.json.JSONArray(quitarBeneficios))
            // Permisos 4e-1 (hz:1c2e2347:D7): el PIN atado a ESTE total y ESTOS beneficios ([LlavesDeAutorizacion.deYaLlego]).
            if (autorizacion != null) put("autorizacion", autorizacion)
        }
        val r = ejecutar(post(ruta(venueId, "online-orders/guardados/$guardadoId/ya-llego"), token, cuerpo, sello = sello), clienteDelCobro)
        r.onSuccess { return runCatching { leerYaLlego(JSONObject(it).getJSONObject("data")) }.getOrDefault(ResultadoYaLlego.SinRespuesta) }
        val rechazo = (r.exceptionOrNull() as? RechazoException)?.rechazo ?: return ResultadoYaLlego.SinRespuesta
        return when {
            rechazo.status == 403 && rechazo.codigo == AUTORIZACION_NO_SIRVE -> ResultadoYaLlego.NoSirveElPin(rechazo.mensaje)
            rechazo.status == 404 && rechazo.codigo == GUARDADO_NOT_FOUND -> ResultadoYaLlego.YaNoEsta
            rechazo.status == 403 -> ResultadoYaLlego.SinPermiso
            rechazo.status >= 500 -> ResultadoYaLlego.SinRespuesta
            // Permisos 4e-1: con PIN, un 408 o 429 tampoco dice si llegó; el PIN se conserva.
            autorizacion != null && rechazo.desconocido() -> ResultadoYaLlego.SinRespuesta
            else -> ResultadoYaLlego.Rechazo(rechazo.mensajeDelServidor ?: rechazo.mensaje)
        }
    }

    private fun leerYaLlego(d: JSONObject): ResultadoYaLlego {
        val orderId = d.textoONulo("orderId")
        val folio = d.textoONulo("folio")
        // Permisos 4e-1 (hz:1c2e2347:D7): sólo con el PIN dice el SERVIDOR si esta caja puede cobrar el folio; sin el campo, null.
        val puedeCobrar = if (d.isNull("puedeCobrar")) null else d.optBoolean("puedeCobrar")
        // La cuenta ya existía: lo que diga su estado de HOY.
        fun segunSuEstado() = when (d.textoONulo("estadoFolio")) {
            "POR_PAGAR" -> if (orderId == null || folio == null) ResultadoYaLlego.Desconocido else ResultadoYaLlego.Cobrar(orderId, folio, puedeCobrar)
            "POR_ENTREGAR" -> if (orderId == null || folio == null) ResultadoYaLlego.Desconocido else ResultadoYaLlego.Entregar(orderId, folio, enCero = false)
            "EN_ESPERA" -> ResultadoYaLlego.EnEspera(salidaDe(d)?.sale)
            "ENTREGADO" -> ResultadoYaLlego.YaEntregado
            "CANCELADO" -> ResultadoYaLlego.SeCancelo
            else -> ResultadoYaLlego.Desconocido
        }
        return when (d.textoONulo("outcome")) {
            "OK" ->
                if (orderId == null || folio == null) ResultadoYaLlego.Desconocido
                // Permisos 4e-1: el reenvío con el MISMO PIN que ya lo había convertido se lee como `YA_LLEGO` (como la TPV). Y uno que espera
                // su hora viene pagado, pero no es «no hay nada por cobrar» (hz:a5bfc2b4:D1).
                else if (d.optBoolean("aplicadoAqui", false) || d.textoONulo("estadoFolio") == "EN_ESPERA") segunSuEstado()
                else if (d.optBoolean("pagado", false)) ResultadoYaLlego.Entregar(orderId, folio, enCero = true)
                else ResultadoYaLlego.Cobrar(orderId, folio, puedeCobrar)
            "YA_LLEGO" -> segunSuEstado()
            "CANCELADO" -> ResultadoYaLlego.SeCancelo
            "VENCIDO" -> ResultadoYaLlego.Vencido
            "CAMBIO_DE_TOTAL" -> {
                val antes = d.textoONulo("antes")
                val ahora = d.textoONulo("ahora")
                if (antes == null || ahora == null) ResultadoYaLlego.Desconocido
                else ResultadoYaLlego.CambioDeTotal(antes, ahora, textos(d, "quitar"), d.textoONulo("motivo") == "FICHA_INACTIVA")
            }
            "PRODUCTO_NO_DISPONIBLE" -> ResultadoYaLlego.NoDisponible(textos(d, "productos"))
            "NO_SE_PUEDE_CONVERTIR" -> ResultadoYaLlego.NoSePuede
            else -> ResultadoYaLlego.Desconocido
        }
    }

    private fun textos(d: JSONObject, clave: String): List<String> {
        val a = d.optJSONArray(clave) ?: return emptyList()
        return (0 until a.length()).mapNotNull { i -> a.optString(i).takeIf { !a.isNull(i) && it.isNotBlank() } }
    }

    /**
     * hz:be9ff982:D1: «Ya llegó» de uno ya pagado en línea. Igual que [yaLlego], idempotente por su `orderId`: lo que no diga claro cómo quedó es
     * [ResultadoYaLlegoPagado.SinRespuesta] y otro toque es seguro.
     */
    suspend fun yaLlegoPagado(orderId: String, autorizacion: String? = null, sello: Long? = null): ResultadoYaLlegoPagado {
        val (venueId, token) = sesion() ?: return ResultadoYaLlegoPagado.SinRespuesta
        val cuerpo = autorizacion?.let { JSONObject().put("autorizacion", it) }
        val r = ejecutar(post(ruta(venueId, "online-orders/$orderId/ya-llego"), token, cuerpo, sello = sello), clienteDelCobro)
        r.onSuccess { return runCatching { leerYaLlegoPagado(JSONObject(it).getJSONObject("data")) }.getOrDefault(ResultadoYaLlegoPagado.SinRespuesta) }
        val rechazo = (r.exceptionOrNull() as? RechazoException)?.rechazo ?: return ResultadoYaLlegoPagado.SinRespuesta
        return when {
            rechazo.status == 403 && rechazo.codigo == AUTORIZACION_NO_SIRVE -> ResultadoYaLlegoPagado.NoSirveElPin(rechazo.mensaje)
            rechazo.status == 403 -> ResultadoYaLlegoPagado.SinPermiso
            rechazo.status == 404 && rechazo.codigo == ORDER_NOT_FOUND -> ResultadoYaLlegoPagado.YaNoEsta
            rechazo.codigo == PAYMENT_REQUIRED -> rechazo.mensajeDelServidor?.let(ResultadoYaLlegoPagado::FaltaUnPago) ?: ResultadoYaLlegoPagado.Desconocido
            rechazo.desconocido() -> ResultadoYaLlegoPagado.SinRespuesta
            else -> ResultadoYaLlegoPagado.Rechazo
        }
    }

    private fun leerYaLlegoPagado(d: JSONObject): ResultadoYaLlegoPagado = when (d.textoONulo("outcome")) {
        // `YA_LLEGO` y el reenvío con el mismo PIN (`OK` con `aplicadoAqui`) dicen dónde quedó HOY; el primer `OK`, que está por entregar.
        "OK", "YA_LLEGO" -> when (d.textoONulo("estadoFolio")) {
            "POR_ENTREGAR" -> if (d.optBoolean("pagado", false)) ResultadoYaLlegoPagado.Entregar else ResultadoYaLlegoPagado.Desconocido
            "ENTREGADO" -> ResultadoYaLlegoPagado.YaEntregado
            "CANCELADO" -> ResultadoYaLlegoPagado.SeCancelo
            else -> ResultadoYaLlegoPagado.Desconocido
        }
        "VENCIDO_PAGADO" -> ResultadoYaLlegoPagado.Vencido
        "CONFIRMANDO_PAGO" -> ResultadoYaLlegoPagado.ConfirmandoPago
        "CANCELADO" -> ResultadoYaLlegoPagado.SeCancelo
        else -> ResultadoYaLlegoPagado.Desconocido
    }

    /** Cancela un guardado: sólo el SERVIDOR sabe si la clienta ya había llegado (`YA_LLEGO`) o venció. Sin red: [ResultadoCancelarGuardado.SIN_RESPUESTA]. */
    suspend fun cancelarGuardado(guardadoId: String, autorizacion: String? = null, sello: Long? = null): ResultadoCancelarGuardado {
        val (venueId, token) = sesion() ?: return ResultadoCancelarGuardado.SIN_RESPUESTA
        // Permisos 4e-1 (hz:1c2e2347:D7): el PIN atado a ESTE guardado ([LlavesDeAutorizacion.deGuardado]).
        val cuerpo = autorizacion?.let { JSONObject().put("autorizacion", it) }
        val r = ejecutar(post(ruta(venueId, "online-orders/guardados/$guardadoId/cancel"), token, cuerpo, sello = sello), clienteDelCobro)
        r.onSuccess { cuerpo ->
            val outcome = runCatching { JSONObject(cuerpo).getJSONObject("data").textoONulo("outcome") }.getOrNull()
                ?: return ResultadoCancelarGuardado.SIN_RESPUESTA
            return ResultadoCancelarGuardado.entries.firstOrNull { it.name == outcome && it.name in RESPUESTAS_DE_CANCELAR }
                // Permisos 4e-1 (hz:1c2e2347:D7): con PIN, un `outcome` desconocido no dice si se canceló: el PIN se conserva (Codex código r1 #1).
                ?: if (autorizacion != null) ResultadoCancelarGuardado.SIN_RESPUESTA else ResultadoCancelarGuardado.RECHAZO
        }
        val rechazo = (r.exceptionOrNull() as? RechazoException)?.rechazo ?: return ResultadoCancelarGuardado.SIN_RESPUESTA
        return when {
            rechazo.status == 403 && rechazo.codigo == AUTORIZACION_NO_SIRVE -> ResultadoCancelarGuardado.NO_SIRVE_EL_PIN
            rechazo.status == 404 && rechazo.codigo == GUARDADO_NOT_FOUND -> ResultadoCancelarGuardado.YA_NO_ESTA
            rechazo.status == 403 -> ResultadoCancelarGuardado.SIN_PERMISO
            rechazo.status >= 500 -> ResultadoCancelarGuardado.SIN_RESPUESTA
            // Permisos 4e-1: con PIN, un 408 o 429 tampoco dice si se canceló; el PIN se conserva.
            autorizacion != null && rechazo.desconocido() -> ResultadoCancelarGuardado.SIN_RESPUESTA
            else -> ResultadoCancelarGuardado.RECHAZO
        }
    }

    // MARK: - Impresión de la comanda (reclamo + sello; la llave es Order.id)

    /**
     * El reclamo con lo que dijo el servidor (Ruling 9: `posibleRepetida`). `reclamado` = este aparato ganó y debe imprimir; cualquier
     * fallo = no reclamado: nunca se imprime sin reclamo.
     */
    suspend fun reclamarComanda(orderId: String, deviceId: String, autorizacion: String? = null): ReclamoDeImpresion {
        val (venueId, token) = sesion() ?: return ReclamoDeImpresion(false)
        // D661 · R2-3 (Ruling 37): «esta caja imprime la marca POSIBLE REPETIDA»: el SERVIDOR sólo le da un reclamo REPETIDO de un pedido
        // pagado en línea a quien la imprime. Un SERVIDOR viejo ignora la cabecera.
        val r = ejecutar(post(ruta(venueId, "online-orders/$orderId/print/claim"), token, conAutorizacion(autorizacion), deviceId, avisaTarjetas = true))
        if (pinNoSirve(r)) return ReclamoDeImpresion(false, pinNoSirve = true)
        return r.mapCatching { cuerpo ->
            val data = JSONObject(cuerpo).optJSONObject("data")
            ReclamoDeImpresion(
                reclamado = data?.optBoolean("claimed", false) ?: false,
                posibleRepetida = data?.optBoolean("posibleRepetida", false) ?: false,
            )
        }.getOrDefault(ReclamoDeImpresion(false))
    }

    /**
     * D661: «Abrir y cobrar» un pedido pagado con tarjeta en línea en «No, entran solos». Es la aceptación de siempre con la apertura
     * explícita (`{ "abrirPagadoEnLinea": true }`, task-3b-report «Contract»): el SERVIDOR cobra la tarjeta apartada y lo pasa a «Por
     * entregar». Un 409 con el pedido ya `ACCEPTED` (otra caja lo abrió) es [AccionResultado.Hecho]; «confirmando el pago» (otra caja lo
     * está cobrando) es [AccionResultado.ConfirmandoPago]. Sólo en línea: es un cobro con tarjeta y NUNCA se encola.
     */
    suspend fun abrirPagadoEnLinea(orderId: String): AccionResultado {
        // Permisos 4e-1 (hz:1c2e2347:D7): «Abrir y cobrar» no cambia en 4e-1 (nunca lleva PIN): el camino de hoy, sin las lecturas
        // nuevas de [accion] (502–504 como sin conexión, `aplicadoAqui`, PIN que ya no sirve).
        val (venueId, token) = sesion() ?: return AccionResultado.Error("Sin sesión o sin sucursal")
        val cuerpo = JSONObject().put("abrirPagadoEnLinea", true)
        return resultado(ejecutar(post(ruta(venueId, "online-orders/$orderId/accept"), token, cuerpo)), OnlineOrderStatus.ACCEPTED)
    }

    /**
     * D661 (Ruling 14): UN pedido en línea por su propio camino (`GET …/mobile/venues/:venueId/online-orders/:orderId`, `orders:read`), con
     * sus renglones y `needsPrint`. Para la comanda de un pedido de `comandasPorImprimir` que no está en la página de «Por entregar» (otra
     * página, o ya cerrado por el corte del día). Un 404 es «no es un pedido en línea de esta sucursal»: falla, nunca un pedido inventado.
     */
    suspend fun pedidoEnLinea(orderId: String): Result<OnlineOrder> {
        val (venueId, token) = sesion() ?: return sinSesion()
        return ejecutar(get(ruta(venueId, "online-orders/${URLEncoder.encode(orderId, "UTF-8")}"), token, fondo = true))
            .mapCatching { parseOrder(JSONObject(it).getJSONObject("data")) }
            .onFailure { Log.d(TAG, "Pedido $orderId no leído: ${it.message}") }
    }

    /**
     * `true` = quedó sellada. `false` = el SERVIDOR contestó que no: ya estaba sellada, este aparato perdió el reclamo o un 4xx (NO significa
     * «reimprime»). `null` = no contestó (sin red o 5xx): se puede volver a confirmar (hz:a5bfc2b4:D1).
     */
    suspend fun confirmPrint(orderId: String, deviceId: String, autorizacion: String? = null): Boolean? =
        when (confirmarComanda(orderId, deviceId, autorizacion)) {
            ConfirmacionDeComanda.CONFIRMADA -> true
            ConfirmacionDeComanda.NO_QUEDO, ConfirmacionDeComanda.PIN_NO_SIRVE -> false
            ConfirmacionDeComanda.SIN_CONFIRMAR -> null
        }

    /** Permisos 4e-1 (hz:1c2e2347:D7): [confirmPrint] que además distingue el PIN que ya no sirve (la comanda lo olvida). */
    suspend fun confirmarComanda(orderId: String, deviceId: String, autorizacion: String?): ConfirmacionDeComanda {
        val (venueId, token) = sesion() ?: return ConfirmacionDeComanda.SIN_CONFIRMAR
        val r = ejecutar(post(ruta(venueId, "online-orders/$orderId/print/confirm"), token, conAutorizacion(autorizacion), deviceId))
        if (pinNoSirve(r)) return ConfirmacionDeComanda.PIN_NO_SIRVE
        val ok = r.mapCatching { JSONObject(it).optJSONObject("data")?.optBoolean("ok", false) ?: false }
        return when {
            ok.getOrNull() == true -> ConfirmacionDeComanda.CONFIRMADA
            ok.isSuccess || (r.exceptionOrNull() as? RechazoException)?.rechazo?.status in 400..499 -> ConfirmacionDeComanda.NO_QUEDO
            else -> ConfirmacionDeComanda.SIN_CONFIRMAR
        }
    }

    private fun conAutorizacion(autorizacion: String?): JSONObject? = autorizacion?.let { JSONObject().put("autorizacion", it) }

    private fun pinNoSirve(r: Result<String>): Boolean =
        (r.exceptionOrNull() as? RechazoException)?.rechazo?.let { it.status == 403 && it.codigo == AUTORIZACION_NO_SIRVE } == true

    // MARK: - Rappi 2b: «Rappi · por cobrar»

    /**
     * Pedidos de plataforma con efectivo por cobrar (`GET online-orders/delivery-cash`, tope y cursor del servidor). La página 1 se
     * guarda en el aparato tal cual llegó: sin red o con la app recién abierta, la sección sale de ahí ([porCobrarGuardado]). Un
     * SERVIDOR sin la ruta (404) o sin permiso (403) ⇒ `disponible = false`, sin error: la sección simplemente no sale.
     */
    suspend fun porCobrar(cursor: String? = null): Result<ListaPorCobrar> {
        val (venueId, token) = sesion() ?: return sinSesion()
        val consulta = cursor?.let { "?cursor=" + URLEncoder.encode(it, "UTF-8") }.orEmpty()
        val leido = ejecutar(get(ruta(venueId, "online-orders/delivery-cash$consulta"), token, fondo = true))
        val rechazo = (leido.exceptionOrNull() as? RechazoException)?.rechazo
        if (rechazo != null && rechazo.status in setOf(403, 404)) {
            return Result.success(ListaPorCobrar(emptyList(), 0, false, null, disponible = false))
        }
        return leido.mapCatching { cuerpo ->
            parsePorCobrar(cuerpo).also { if (cursor == null) cache.save(CACHE_POR_COBRAR, venueId, cuerpo) }
        }.onFailure { Log.d(TAG, "«Por cobrar» no leído: ${it.message}") }
    }

    /** La última página 1 que llegó del servidor, guardada en el aparato; `null` si nunca se leyó. */
    suspend fun porCobrarGuardado(): ListaPorCobrar? {
        val venueId = secureStorage.venueId ?: return null
        return cache.load(CACHE_POR_COBRAR, venueId)?.let { runCatching { parsePorCobrar(it.json) }.getOrNull() }
    }

    private fun parsePorCobrar(cuerpo: String): ListaPorCobrar {
        val data = JSONObject(cuerpo).getJSONObject("data")
        val lista = data.optJSONArray("orders")
        return ListaPorCobrar(
            // Un renglón dañado se salta: no tumba la lista.
            pedidos = (0 until (lista?.length() ?: 0)).mapNotNull { i ->
                runCatching {
                    val o = lista!!.getJSONObject(i)
                    PedidoPorCobrar(
                        orderId = o.getString("orderId"),
                        orderNumber = o.getString("orderNumber"),
                        provider = o.getString("provider"),
                        customerName = o.textoONulo("customerName"),
                        createdAt = Instant.parse(o.getString("createdAt")),
                        remainingBalanceCents = o.getLong("remainingBalanceCents"),
                        saleCents = o.getLong("saleCents"),
                        tipCents = o.getLong("tipCents"),
                        thirdPartyCents = o.getLong("thirdPartyCents"),
                        thirdPartyLabel = o.getString("thirdPartyLabel"),
                    )
                }.onFailure { Log.w(TAG, "Pedido por cobrar #$i ignorado por malformado: ${it.message}") }.getOrNull()
            },
            total = data.optInt("total", 0),
            truncated = data.optBoolean("truncated", false),
            nextCursor = data.textoONulo("nextCursor"),
        )
    }

    // MARK: - Tienda híbrida: «Por pagar» / «Por entregar»

    /**
     * `GET online-orders/to-pay` (+ `?section=toPay|toDeliver&cursor=…` para «Cargar más»). [conLatido] manda la cabecera que avisa
     * al servidor que ESTE aparato cobra folios (sólo pantallas que cobran; el vigilante y el panel no). La página 1 sin sección se
     * guarda en el aparato ([porPagarGuardado]). 403/404 ⇒ `disponible = false`, sin error.
     * D661 · R2-1 (Ruling 35): [avisaTarjetas] manda `x-online-orders-card-alert: 1` («esta caja avisa los pagados en línea»). Sólo el
     * compás del vigilante, con la ventana a la vista; la pantalla y «Cargar más» nunca (una visita breve no debe ofrecer la tarjeta).
     * Ruling 93: se pregunta al ARMAR la petición, ya con el candado de la página 1 ([lecturaDePagina1]), no antes de esperarlo.
     */
    suspend fun porPagar(conLatido: Boolean, seccion: String? = null, cursor: String? = null, avisaTarjetas: () -> Boolean = { false }, q: String? = null): Result<ListaPorPagar> =
        // R103: la página 1 se lee ENTERA bajo [lecturaDePagina1]; «Cargar más» (sección y cursor) no la espera.
        if (seccion != null || cursor != null) {
            leerPorPagar(conLatido, seccion, cursor, avisaTarjetas, q)
        } else {
            lecturaDePagina1.withLock { leerPorPagar(conLatido, null, null, avisaTarjetas, null) }
        }

    /**
     * R104/R105 (Codex r6 #2, r7 #1): el plazo TOTAL de cada lectura de «Por pagar», página 1 y extras (`callTimeout`: conectar,
     * esperar y leer TODO el cuerpo). El plazo de lectura del cliente vale por cada lectura del socket: una respuesta a gotas nunca lo
     * vencía. Al vencer, OkHttp corta la llamada y falla como sin red: la página 1 suelta [lecturaDePagina1] y nada se aplica. En
     * tiempo real (no el virtual de las corrutinas de prueba). Las pruebas lo acortan.
     */
    internal var plazoTotalDeFoliosMs: Long = 20_000L

    /**
     * 🔴 R103 (Codex r5): el número de R102 dice cuándo SALIÓ la petición, no qué tan nueva es la foto del servidor; con dos lecturas a
     * la vez el servidor puede atender la segunda primero. Así que la página 1 de «Por pagar» se lee ENTERA bajo este candado (red,
     * leer y guardar la copia): la bandeja y el vigilante, que comparten este repositorio único, nunca se enciman, y cada lectura sale
     * hacia el servidor después de que la anterior ya llegó. Orden fijo de candados: éste y luego [copiaDeFolios]; nada toma la copia y
     * luego éste. Una lectura cancelada lo suelta al instante ([ejecutarCancelable]) y nunca se aplica.
     */
    private val lecturaDePagina1 = Mutex()

    private suspend fun leerPorPagar(conLatido: Boolean, seccion: String?, cursor: String?, avisaTarjetas: () -> Boolean, q: String?): Result<ListaPorPagar> {
        val (venueId, token) = sesion() ?: return sinSesion()
        // R102 (segunda red): el número de la lectura se toma ANTES de la red: lo que cuenta es cuándo se PIDIÓ, no cuándo llegó.
        val numero = secuenciaDeLecturas.incrementAndGet()
        val consulta = listOfNotNull(
            seccion?.let { "section=" + URLEncoder.encode(it, "UTF-8") },
            cursor?.let { "cursor=" + URLEncoder.encode(it, "UTF-8") },
            // La búsqueda de guardados sólo existe con su sección.
            q?.takeIf { seccion == "alLlegar" }?.let { "q=" + URLEncoder.encode(it, "UTF-8") },
        ).joinToString("&").let { if (it.isEmpty()) "" else "?$it" }
        val cliente = client.newBuilder().callTimeout(plazoTotalDeFoliosMs, java.util.concurrent.TimeUnit.MILLISECONDS).build()
        // D661 · R2-1: sólo quien llama con [avisaTarjetas] (el compás del vigilante a la vista) se anuncia como caja que avisa. El SERVIDOR
        // sólo la cuenta con `orders:update` (task-3b-report, «Contract»). Ruling 93: se pregunta aquí, al armar la petición.
        val leido = ejecutarCancelable(
            get(ruta(venueId, "online-orders/to-pay$consulta"), token, fondo = true, latido = conLatido, avisaTarjetas = avisaTarjetas(), alLlegar = true), cliente,
        )
        val rechazo = (leido.exceptionOrNull() as? RechazoException)?.rechazo
        if (rechazo != null && rechazo.status in setOf(403, 404)) {
            val vieja = seccion == null && cursor == null && copiaDeFolios.withLock { numero <= (secuenciaDeLaCopia[venueId] ?: 0L) }
            return Result.success(parsePorPagar("{\"data\":{}}").copy(disponible = false, showTile = false, masViejaQueLaCopia = vieja, numero = numero))
        }
        val lista = leido.mapCatching { parsePorPagar(it) }.onFailure { Log.d(TAG, "«Por pagar» no leído: ${it.message}") }
        if (seccion != null || cursor != null) return lista
        return lista.map {
            when (guardarCopia(venueId, leido.getOrThrow(), it, numero)) {
                Guardado.GUARDADA -> it.copy(numero = numero)
                Guardado.FALLO -> it.copy(copiaGuardada = false, numero = numero)
                Guardado.VIEJA -> it.copy(copiaGuardada = false, masViejaQueLaCopia = true, numero = numero)
            }
        }
    }

    /**
     * R102: la bandeja y el vigilante leen `to-pay` por separado y la red puede entregar al revés. Cada lectura de la página 1 lleva su
     * número ([secuenciaDeLecturas], tomado antes de la red, en este repositorio ÚNICO que comparten) y la copia recuerda el de la
     * lectura que la dejó ([secuenciaDeLaCopia]). En memoria basta: tras reiniciar, toda lectura nueva se pidió después de la copia.
     */
    private val secuenciaDeLecturas = java.util.concurrent.atomic.AtomicLong()
    private val secuenciaDeLaCopia = mutableMapOf<String, Long>()

    private enum class Guardado { GUARDADA, VIEJA, FALLO }

    /** Una escritura a la vez sobre la copia de «Por pagar»: la de cada lectura y la de lo escondido no se pisan. */
    private val copiaDeFolios = Mutex()

    /**
     * R101: la página 1 queda como la copia guardada, junto con lo escondido que todavía aplica ([ocultosQueSiguen]), en UNA sola
     * escritura. R102: sólo si se PIDIÓ después de la lectura que dejó la copia de ahora; si no, se descarta (la copia sólo avanza).
     */
    private suspend fun guardarCopia(venueId: String, cuerpo: String, lista: ListaPorPagar, numero: Long): Guardado = copiaDeFolios.withLock {
        if (numero <= (secuenciaDeLaCopia[venueId] ?: 0L)) {
            Log.d(TAG, "«Por pagar»: respuesta $numero más vieja que la copia (${secuenciaDeLaCopia[venueId]}): se descarta")
            return@withLock Guardado.VIEJA
        }
        try {
            val previos = cache.load(CACHE_POR_PAGAR, venueId)?.let { ocultosDe(JSONObject(it.json)) }.orEmpty()
            // Codex r5: `PayloadCache.load` se traga la cancelación y devuelve null: una lectura cancelada aquí NO escribe (R103: una
            // lectura cancelada nunca se aplica), en vez de guardar la copia sin lo escondido. Ya empezada la escritura, termina entera.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            // W-1 (Codex r4): la copia y su número de lectura van juntos: una cancelación (app a segundo plano) entre los dos dejaba la
            // copia nueva con el número viejo y la pantalla ya no la reconocía como más nueva.
            withContext(kotlinx.coroutines.NonCancellable) {
                cache.saveDurable(CACHE_POR_PAGAR, venueId, conOcultos(cuerpo, ocultosQueSiguen(previos, lista), System.currentTimeMillis()))
                secuenciaDeLaCopia[venueId] = numero
            }
            Guardado.GUARDADA
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "❌ No se pudo guardar la copia de «Por pagar»: ${e.message}")
            Guardado.FALLO
        }
    }

    /**
     * R101: lo escondido tras una acción confirmada se guarda en la MISMA copia que la lista (misma fila, una escritura), con la edad de
     * esa lista intacta. `false` si no hay copia o no se pudo escribir (queda sólo en memoria hasta la siguiente lectura buena).
     */
    suspend fun guardarOcultos(ocultos: Map<String, HuellaDeFolio>): Boolean {
        val venueId = secureStorage.venueId ?: return false
        return copiaDeFolios.withLock {
            try {
                val actual = cache.load(CACHE_POR_PAGAR, venueId) ?: return@withLock false
                val raiz = JSONObject(actual.json)
                cache.saveDurable(CACHE_POR_PAGAR, venueId, conOcultos(actual.json, ocultos, raiz.optLong(GUARDADA_EN, actual.updatedAt)))
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "❌ No se pudo guardar lo escondido de «Por pagar»: ${e.message}")
                false
            }
        }
    }

    /** La última página 1 que llegó del servidor, con su edad y lo escondido; `null` si nunca se leyó. */
    suspend fun porPagarGuardado(): ListaPorPagar? {
        val venueId = secureStorage.venueId ?: return null
        // W-1: la copia y el número de la lectura que la dejó, juntos (bajo el mismo candado con que se escriben).
        val (c, numero) = copiaDeFolios.withLock { cache.load(CACHE_POR_PAGAR, venueId) to (secuenciaDeLaCopia[venueId] ?: 0L) }
        c ?: return null
        return runCatching {
            val raiz = JSONObject(c.json)
            // La edad es la de la LISTA: guardar lo escondido no la rejuvenece.
            val edad = if (raiz.has(GUARDADA_EN)) ((System.currentTimeMillis() - raiz.getLong(GUARDADA_EN)) / 60_000).coerceAtLeast(0) else c.ageMinutes
            parsePorPagar(c.json).copy(guardadoHaceMin = edad, ocultos = ocultosDe(raiz), numero = numero)
        }.getOrNull()
    }

    private fun conOcultos(cuerpo: String, ocultos: Map<String, HuellaDeFolio>, guardadaEn: Long): String {
        val json = JSONObject()
        ocultos.forEach { (id, h) ->
            json.put(
                id,
                JSONObject().put("seccion", h.seccion).put("status", h.status.name).put("remainingCents", h.remainingCents)
                    .put("quedo", h.quedo?.name),
            )
        }
        return JSONObject(cuerpo).put(OCULTOS, json).put(GUARDADA_EN, guardadaEn).toString()
    }

    private fun ocultosDe(raiz: JSONObject): Map<String, HuellaDeFolio> {
        val json = raiz.optJSONObject(OCULTOS) ?: return emptyMap()
        return json.keys().asSequence().mapNotNull { id ->
            val h = json.optJSONObject(id) ?: return@mapNotNull null
            id to HuellaDeFolio(
                h.optString("seccion"), OnlineOrderStatus.from(h.optString("status")), h.optLong("remainingCents"),
                quedo = h.textoONulo("quedo")?.let { OnlineOrderStatus.from(it) },
            )
        }.toMap()
    }

    private fun parsePorPagar(cuerpo: String): ListaPorPagar {
        val data = JSONObject(cuerpo).getJSONObject("data")
        val counts = data.optJSONObject("counts")
        val cursores = data.optJSONObject("nextCursors")
        // Un folio dañado se salta: no tumba la lista (el aviso de un folio real no puede depender de otro roto).
        fun folios(clave: String): List<OnlineOrder> {
            val lista = data.optJSONArray(clave)
            return (0 until (lista?.length() ?: 0)).mapNotNull { i ->
                runCatching { parseOrder(lista!!.getJSONObject(i)) }
                    .onFailure { Log.w(TAG, "Folio $clave #$i ignorado por malformado: ${it.message}") }.getOrNull()
            }
        }
        val porEntregar = folios("toDeliver")
        val aEntregar = counts?.optInt("toDeliver") ?: 0
        return ListaPorPagar(
            disponible = true,
            showTile = data.optBoolean("showTile", false),
            pollSeconds = data.optInt("pollSeconds", 600),
            counts = ConteosPorPagar(
                counts?.optInt("toPay") ?: 0, aEntregar,
                alLlegar = counts?.optInt("alLlegar") ?: 0,
                alLlegarCoincidencias = counts?.takeIf { it.has("alLlegarCoincidencias") && !it.isNull("alLlegarCoincidencias") }?.optInt("alLlegarCoincidencias"),
                // hz:a5bfc2b4:D1: si no llega (o no se entiende), los que esperan en esta página.
                enEspera = ((counts?.opt("enEspera") as? Number)?.toInt() ?: porEntregar.count { it.salida != null }).coerceIn(0, aEntregar.coerceAtLeast(0)),
            ),
            alLlegar = renglones(data, "alLlegar", ::parseGuardado),
            porPagar = folios("toPay"),
            porEntregar = porEntregar,
            nextCursors = CursoresPorPagar(cursores?.textoONulo("toPay"), cursores?.textoONulo("toDeliver"), cursores?.textoONulo("alLlegar")),
            tarjetasPorAbrir = renglones(data, "tarjetasPorAbrir") { t ->
                TarjetaPorAbrir(
                    orderId = t.getString("orderId"),
                    orderNumber = t.getString("orderNumber"),
                    customerName = t.textoONulo("customerName"),
                    // Ruling 13: PESOS (no existe `totalCents`), con decimal exacto.
                    totalCents = pesosACentavos(t, "total"),
                    createdAt = Instant.parse(t.getString("createdAt")),
                    cobrando = t.optBoolean("cobrando", false),
                )
            },
            comandasPorImprimir = renglones(data, "comandasPorImprimir") { c ->
                ComandaPorImprimir(c.getString("orderId"), c.optString("orderNumber"))
            },
            proximaSalida = data.textoONulo("proximaSalida")?.let { runCatching { Instant.parse(it) }.getOrNull() },
            horaDelServidor = data.textoONulo("serverTime")?.let { runCatching { Instant.parse(it) }.getOrNull() },
        )
    }

    /** Uno sin `orderId` ni `guardadoId`, sin `folio` o con un `desenlace` que no conocemos lanza: [renglones] lo salta, nunca la lista. */
    private fun parseGuardado(g: JSONObject): GuardadoParaCaja {
        val lineas = g.optJSONArray("lines")
        fun instante(k: String) = g.textoONulo(k)?.let { runCatching { Instant.parse(it) }.getOrNull() }
        // hz:be9ff982:D1: con cuenta es uno ya pagado en línea (o que el banco confirma) y no se queda con `guardadoId`: por él se cobra y se cancela.
        val orderId = g.textoONulo("orderId")
        return GuardadoParaCaja(
            // `getString` de un `null` explícito da el texto "null": se descarta igual que una llave ausente.
            guardadoId = if (orderId != null) null else g.textoONulo("guardadoId") ?: error("guardado sin guardadoId"),
            folio = g.textoONulo("folio") ?: error("guardado sin folio"),
            nombre = g.textoONulo("customerName"),
            totalCents = pesosACentavos(g, "total"),
            renglones = (0 until (lineas?.length() ?: 0)).map { i ->
                val l = lineas!!.getJSONObject(i)
                val mods = l.optJSONArray("modifiers")
                RenglonDeGuardado(
                    nombre = l.textoONulo("name"),
                    cantidad = l.optInt("quantity", 1),
                    nota = l.textoONulo("note"),
                    extras = (0 until (mods?.length() ?: 0)).mapNotNull { j ->
                        val m = mods!!.getJSONObject(j)
                        m.textoONulo("name")?.let { it to m.optInt("quantity", 1) }
                    },
                )
            },
            valeHasta = instante("valeHasta"),
            abrimos = instante("abrimos"),
            createdAt = instante("createdAt"),
            desenlace = g.textoONulo("desenlace")?.let { DesenlaceDeGuardado.valueOf(it) },
            salida = salidaDe(g),
            orderId = orderId,
            pagado = orderId != null && g.optBoolean("pagado", false),
        )
    }

    /** D661: una lista opcional del SERVIDOR; un servidor viejo no la manda (vacía) y un renglón dañado se salta sin tumbar la lista. */
    private fun <T> renglones(data: JSONObject, clave: String, leer: (JSONObject) -> T): List<T> {
        val lista = data.optJSONArray(clave) ?: return emptyList()
        return (0 until lista.length()).mapNotNull { i ->
            runCatching { leer(lista.getJSONObject(i)) }
                .onFailure { Log.w(TAG, "$clave #$i ignorado por malformado: ${it.message}") }.getOrNull()
        }
    }

    // MARK: - Saldo

    /**
     * El saldo a cobrar lo dice el servidor (`preBillBalance.remainingBalanceCents`); la app nunca lo recalcula desde renglones.
     * D4 (28-oct): de la MISMA respuesta sale el precio de cada producto, sólo para «Ver productos». Un producto incompleto
     * (sin nombre, sin `total`, por peso) o un pago previo dejan [SaldoDelPedido.precios] en null; el saldo se cobra igual.
     */
    suspend fun saldoDelPedido(orderId: String): Result<SaldoDelPedido> {
        val (venueId, token) = sesion() ?: return sinSesion()
        return ejecutar(get(ruta(venueId, "orders/$orderId"), token, rapida = true).newBuilder().conPagadosAlLlegar().build(), clienteDelCobro).mapCatching {
            val orden = JSONObject(it).getJSONObject("order")
            val balance = orden.getJSONObject("preBillBalance")
            val saldo = balance.getLong("remainingBalanceCents")
            // Con cualquier pago previo la lista no se enseña: un abono y un cargo iguales cuadrarían la suma por casualidad.
            val sinPagos = balance.optLong("totalPaidCents", -1L) == 0L
            SaldoDelPedido(
                saldo, if (sinPagos) runCatching { precios(orden) }.getOrNull() else null,
                estadoDeLaCuenta = orden.textoONulo("status"),
                pagadoA = runCatching { ultimoCobro(orden) }.getOrNull(),
                pagos = runCatching { pagosCompletados(orden) }.getOrNull(),
                cliente = orden.textoONulo("customerId")?.let { id ->
                    ClienteDelFolio(id, orden.textoONulo("customerDisplayName") ?: "Cliente sin nombre") // como `OrderDetail.clientaLigada`
                },
            )
        }
    }

    /** D13: los ids de los pagos `COMPLETED` de la orden (los que su saldo ya cuenta); null si la respuesta no trae la lista. */
    private fun pagosCompletados(orden: JSONObject): Set<String>? {
        val pagos = orden.optJSONArray("payments") ?: return null
        return (0 until pagos.length()).mapNotNull { i ->
            pagos.getJSONObject(i).takeIf { it.optString("status") == "COMPLETED" }?.textoONulo("id")
        }.toSet()
    }

    /** La hora del último cobro que entró (`COMPLETED` y positivo: un reembolso o un intento fallido no cuentan); null si no hay. */
    private fun ultimoCobro(orden: JSONObject): Instant? {
        val pagos = orden.optJSONArray("payments") ?: return null
        return (0 until pagos.length()).mapNotNull { i ->
            val p = pagos.getJSONObject(i)
            if (p.optString("status") != "COMPLETED" || p.optDouble("amount", 0.0) <= 0.0) return@mapNotNull null
            p.textoONulo("createdAt")?.let { runCatching { Instant.parse(it) }.getOrNull() }
        }.maxOrNull()
    }

    private fun precios(orden: JSONObject): List<PrecioDeRenglon> {
        val items = orden.getJSONArray("items")
        return (0 until items.length()).map { i ->
            val o = items.getJSONObject(i)
            require(o.isNull("weightQuantity") && !o.isNull("total")) { "renglón sin precio o por peso" }
            PrecioDeRenglon(
                name = o.textoONulo("productName") ?: error("sin nombre"),
                quantity = o.getInt("quantity"),
                totalCents = pesosACentavos(o, "total"),
                note = o.textoONulo("notes"),
                modifierNames = o.optJSONArray("modifiers")?.let { m -> (0 until m.length()).map { m.getJSONObject(it).getString("name") } }.orEmpty(),
            )
        }
    }

    internal companion object {
        const val TRAY_HEADER = "x-online-orders-tray"
        const val DEVICE_HEADER = "x-device-id"
        const val TO_PAY_HEADER = "x-online-orders-to-pay"
        /**
         * hz:a5bfc2b4:D1: esta caja sabe enseñar lo ya pagado que espera la hora de su salida. Va junto con la de arriba en TODA lectura de
         * `to-pay`: sin ella el SERVIDOR no manda esos pedidos y la tienda no los ofrece. Un SERVIDOR viejo no la mira.
         */
        const val SALIDA_HEADER = "x-online-orders-salida"
        const val GUARDADO_NOT_FOUND = "GUARDADO_NOT_FOUND"
        const val ORDER_NOT_FOUND = "ORDER_NOT_FOUND"
        const val PAYMENT_REQUIRED = "PAYMENT_REQUIRED"
        /** Permisos 4e-1 (hz:1c2e2347:D7): el `code` del 403 cuando el PIN del gerente ya no sirve para esa acción. */
        const val AUTORIZACION_NO_SIRVE = "AUTORIZACION_NO_SIRVE"
        /** Permisos 4e-1: un reenvío de «Aceptar» con el mismo PIN es hecho si el pedido sigue aceptado o ya avanzó (como el SERVIDOR). */
        val ESTADOS_DE_ACEPTADO = setOf(OnlineOrderStatus.ACCEPTED, OnlineOrderStatus.READY, OnlineOrderStatus.COMPLETED)
        val RESPUESTAS_DE_CANCELAR = setOf("CANCELADO", "CANCELADO_POR_CLIENTA", "YA_LLEGO", "VENCIDO")
        /**
         * D661: en `to-pay`, la caja suena y abre los pagados en línea (el SERVIDOR la cuenta como «caja que avisa» sólo con `orders:update`);
         * en el reclamo de la comanda (R2-3), imprime la marca «POSIBLE REPETIDA».
         */
        const val CARD_ALERT_HEADER = "x-online-orders-card-alert"
        const val CACHE_POR_PAGAR = "to_pay"
        /** R101: llaves que el aparato agrega a su copia de «Por pagar» (el SERVIDOR nunca las manda). */
        const val OCULTOS = "ocultosDelAparato"
        const val GUARDADA_EN = "guardadaEnMs"
        const val CACHE_POR_COBRAR = "delivery_cash"
    }
}
