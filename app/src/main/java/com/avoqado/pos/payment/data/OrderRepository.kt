package com.avoqado.pos.payment.data

import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.CargaDeFondo
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.cancelarPorAbandono
import com.avoqado.pos.core.data.network.conPagadosAlLlegar
import com.avoqado.pos.core.data.network.conSello
import com.avoqado.pos.core.data.network.selloDeLaPasadaEnCurso
import com.avoqado.pos.loyalty.data.SaleStampOutcome
import com.avoqado.pos.payment.data.model.CreateOrderRequest
import com.avoqado.pos.payment.data.model.CreateOrderResponse
import com.avoqado.pos.payment.data.model.DeOtroCliente
import com.avoqado.pos.payment.data.model.OrderData
import com.avoqado.pos.payment.domain.CancelacionDeCobro
import com.avoqado.pos.payment.domain.ResultadoDeCancelarOrden
import com.avoqado.pos.pos.data.model.CambioDePrecio
import com.avoqado.pos.pos.data.model.preciosDeExtrasQueVioElCliente
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class OrderRepository @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
    private val capturedPayments: com.avoqado.pos.core.data.local.database.PendingPaymentDao? = null,
    /**
     * 🔴 D2, rediseño r9: el 2xx comprobado saca la reserva de `EN_VUELO` y anota su venta en el cajón en UNA escritura
     * ([SalidaDelApartado]). null sólo en pruebas que no miran el cajón; Hilt y Guice lo inyectan siempre.
     */
    private val salida: SalidaDelApartado? = null,
    /** D22: «el servidor ya confirmó un cobro de esta sucursal»; Ventas e Informes se recargan solos con esto. */
    private val avisosDeVentas: com.avoqado.pos.core.data.sync.AvisosDeVentasSubidas = com.avoqado.pos.core.data.sync.AvisosDeVentasSubidas(),
    /** D12: la marca «la abrió aquí» de la orden que [createOrder] crea (venta dividida o con tarjeta). */
    private val cuentasAbiertasAqui: com.avoqado.pos.orders.data.CuentasAbiertasAqui? = null,
) {
    /**
     * Cliente SOLO para la ruta del dinero (crear orden, cobrar efectivo, fast).
     *
     * Rendirse rápido y ENCOLAR es el diseño (patrón Square: intenta, falla
     * rápido, guarda local): un timeout ya es un error encolable
     * (`isQueueableError`), así que esto no abre ningún camino nuevo — solo
     * llega en ~15 s al mismo código que antes tardaba 30–60 en alcanzarse,
     * que era lo que congelaba al cajero con fila.
     *
     * Es seguro reintentar después gracias a las llaves de idempotencia
     * (`externalId` en la orden, `idempotencyKey` en el pago): si el intento
     * lento SÍ aterrizó en el server, el replay deduplica en vez de duplicar.
     *
     * 🔴 NO usar para: terminal (310 s a propósito — espera a que pasen la
     * tarjeta), catálogo/reportes (en red lenta sí tardan y ahí no hay cola
     * que los salve), ni adjuntar cliente/recibos (no bloquean el cobro).
     */
    private val moneyClient: OkHttpClient = client.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .apply {
            // 🔴 El plazo de 15 s y el teclado del PIN son incompatibles: el
            // teclado se abre DENTRO de la llamada, así que un gerente que
            // tarda en llegar hacía que OkHttp cancelara con
            // `InterruptedIOException` — un fallo de RED a ojos de
            // `isQueueableError`. Resultado medido en el review: una venta que
            // el server rechazó por permisos quedaba encolada, pintada como
            // cobrada y con comanda impresa.
            //
            // Se marca en el CLIENTE y no en cada llamada para que ningún call
            // site nuevo pueda olvidarlo. Va en la posición 0 porque el
            // `ForbiddenInterceptor` viene copiado de `client` y tiene que ver
            // la petición YA marcada.
            interceptors().add(0, okhttp3.Interceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header(ForbiddenInterceptor.FAIL_FAST_HEADER, "1")
                        // D12: el interceptor del principal da a esta ruta el plazo corto y la saca directo a la cola si la
                        // anterior se quedó sin respuesta y el servidor sigue sin contestar (`RendirseRapido`).
                        .header(com.avoqado.pos.core.data.network.RendirseRapido.HEADER, "1")
                        .build(),
                )
            })
        }
        .build()

    /**
     * «Pagar después» (27-oct, R2-2): el cliente de [moneyClient] SIN reenvíos propios. Si OkHttp reenviara solo un POST cuya
     * respuesta se perdió, un 4xx del segundo envío «probaría» que no se creó la cuenta que el primero sí creó. Sin reenvío, un
     * corte es «sin respuesta» y la fila conserva su llave.
     *
     * 🔴 Y sin conexiones reusadas (`ConnectionPool(0, …)`): apagar el reenvío también apaga la reconexión de una conexión
     * keep-alive que el servidor ya cerró, y en un aparato real el POST fallaba casi siempre («unexpected end of stream»,
     * medido en la D3 el 21-sep; memoria `reintento-de-conexion-no-es-reenvio-de-peticion`). Una conexión nueva por cuenta
     * cuesta un saludo TLS; una rancia costaba un «Sin conexión» falso.
     */
    private val payLaterClient: OkHttpClient = moneyClient.newBuilder()
        .retryOnConnectionFailure(false)
        .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS))
        .build()

    /**
     * POST de una cuenta de «Pagar después» con el cuerpo YA armado (la llave de la venta adentro). Lee el código y el cuerpo
     * crudos: aquí no pasa el `ServerException(409)` sintético de [createOrder] tras un 201 (Codex r1 #2). Sin respuesta ⇒
     * `IOException`. Sin sesión ⇒ un 401 sin cuerpo: es lo que diría el servidor.
     */
    suspend fun enviarPagarDespues(venueId: String, cuerpo: String): RespuestaCruda {
        val token = secureStorage.accessToken ?: return RespuestaCruda(401, null, null, "")
        val request = Request.Builder()
            .url("$baseUrl/mobile/venues/$venueId/orders")
            .header("Authorization", "Bearer $token")
            .post(cuerpo.toRequestBody("application/json".toMediaType()))
            .conQuienLaHizo()
            .build()
        return withContext(Dispatchers.IO) {
            payLaterClient.newCall(request).execute().use {
                RespuestaCruda(it.code, it.header("content-type"), it.header("ngrok-error-code"), it.body?.string().orEmpty(),
                    it.header("X-Correlation-ID"))
            }
        }
    }

    /** hz:5e806e4b:D10: con el sello de la pasada en curso (la sesión de quien hizo la cuenta) y, si es de otra persona, de fondo. */
    private suspend fun Request.Builder.conQuienLaHizo(): Request.Builder {
        if (CargaDeFondo.activa()) header(ForbiddenInterceptor.BACKGROUND_HEADER, "1")
        return conSello(selloDeLaPasadaEnCurso())
    }

    /** D9: cierra la llave de una «Pagar después» rechazada al reenviarse. Ver [leerCierreDeLlave] y `PayLaterQueue.trasElRechazo`. */
    suspend fun cerrarLlaveDePagarDespues(venueId: String, llave: String, customerId: String? = null): RespuestaCruda {
        val token = secureStorage.accessToken ?: return RespuestaCruda(401, null, null, "")
        val request = Request.Builder()
            .url("$baseUrl/mobile/venues/$venueId/orders/by-external-id/$llave/release")
            .header("Authorization", "Bearer $token")
            .post(buildJsonObject { customerId?.let { put("customerId", it) } }.toString().toRequestBody("application/json".toMediaType()))
            .conQuienLaHizo()
            .build()
        return withContext(Dispatchers.IO) {
            payLaterClient.newCall(request).execute().use {
                RespuestaCruda(it.code, it.header("content-type"), it.header("ngrok-error-code"), it.body?.string().orEmpty(),
                    it.header("X-Correlation-ID"))
            }
        }
    }

    /**
     * Rumbo A (hz:ca384958:D3): la cotización del premio combo. Plazo de 8 s y sin el teclado del PIN (el SERVIDOR quita el permiso del
     * gerente de esta ruta). Sin `RendirseRapido`: una cotización sin respuesta no debe mandar a la cola el siguiente cobro en efectivo.
     */
    private val quoteClient: OkHttpClient = client.newBuilder()
        .callTimeout(8, TimeUnit.SECONDS)
        .apply {
            interceptors().add(0, okhttp3.Interceptor { chain ->
                chain.proceed(chain.request().newBuilder().header(ForbiddenInterceptor.FAIL_FAST_HEADER, "1").build())
            })
        }
        .build()

    /**
     * Rumbo A (hz:ca384958:D3): `POST /mobile/venues/:venueId/orders/stamp-reward-quote` con el cuerpo del alta ya armado
     * (`cuerpoDeLaCotizacion`). Cancelar la corrutina cancela la llamada. Nunca lanza salvo la cancelación.
     */
    suspend fun cotizarCombo(venueId: String, cuerpo: String): com.avoqado.pos.loyalty.data.ResultadoDeCotizacion {
        val token = secureStorage.accessToken ?: return com.avoqado.pos.loyalty.data.ResultadoDeCotizacion.SinRespuesta(sinRed = false)
        val request = Request.Builder()
            .url("$baseUrl/mobile/venues/$venueId/orders/stamp-reward-quote")
            .header("Authorization", "Bearer $token")
            .post(cuerpo.toRequestBody("application/json".toMediaType()))
            .build()
        val r = try {
            quoteClient.newCall(request).respuestaCancelable()
        } catch (e: java.io.IOException) {
            // La renovación que el SERVIDOR sí contestó (5xx/429) no es falta de red (mismo criterio que el escaneo, D53 r1 #5).
            val sinRed = !(e is com.avoqado.pos.core.data.network.SesionSinRenovar && e.motivo.startsWith("servidor"))
            return com.avoqado.pos.loyalty.data.ResultadoDeCotizacion.SinRespuesta(sinRed)
        }
        return leerCotizacion(r.code, r.contentType, r.ngrokError, r.body)
    }

    /** Código, tipo y cuerpo de la respuesta. Cancelar la corrutina cancela la llamada HTTP ([okhttp3.Call.cancel]). */
    private suspend fun okhttp3.Call.respuestaCancelable(): RespuestaCruda =
        kotlinx.coroutines.suspendCancellableCoroutine { espera ->
            espera.invokeOnCancellation { cancelarPorAbandono(it) }
            enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (espera.isActive) espera.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val leido = runCatching {
                        response.use {
                            RespuestaCruda(it.code, it.header("content-type"), it.header("ngrok-error-code"), it.body?.string().orEmpty(),
                                it.header("X-Correlation-ID"))
                        }
                    }
                    if (espera.isActive) espera.resumeWith(leido)
                }
            })
        }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /**
     * Seam de pruebas: apuntar a un MockWebServer. En producción es [ApiConstants.BASE_URL].
     *
     * Lo usan [cancelOrder], [createOrder], las ligas de cliente y la consulta del sello —el resto del repositorio arma la URL
     * con la constante—: son las llamadas cuya LECTURA de la respuesta hay que poder fijar por caso.
     */
    @androidx.annotation.VisibleForTesting
    internal var baseUrl: String = ApiConstants.BASE_URL

    /**
     * Último `stampsEnabled` que dijo el servidor, POR NEGOCIO (attach o consulta del sello): decide si una venta
     * encolada sin red puede prometer «El sello se suma al sincronizar». null = no se sabe ⇒ no se promete.
     * 🔴 También queda en las preferencias del aparato ([SecureStorage.programaDeSellosActivo]) y se lee de ahí si la
     * memoria no lo tiene: sólo en memoria, tras reiniciar la app SIN red la promesa nunca salía (spec §4.1; revisión
     * final, Minor #7).
     */
    private val programaDeSellosPorNegocio = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    fun programaDeSellosActivo(venueId: String): Boolean? =
        programaDeSellosPorNegocio[venueId] ?: secureStorage.programaDeSellosActivo(venueId)

    private fun recordarProgramaDeSellos(venueId: String, sello: SaleStampOutcome) {
        programaDeSellosPorNegocio[venueId] = sello.stampsEnabled
        secureStorage.setProgramaDeSellosActivo(venueId, sello.stampsEnabled)
    }

    /** D14: lo que hace falta de la respuesta de crear la venta para saber si un 4xx lo dijo NUESTRA API ([esRechazoDeLaApi]). */
    private class RespuestaDeCrear(
        val code: Int,
        val body: String,
        val contentType: String?,
        val ngrokError: String?,
        val correlationId: String?,
    )

    // MARK: - Exception types

    /**
     * @param cambiosDePrecio sólo en el 409 `ORDER_PRICE_CHANGED` al crear una orden («se cobra el precio que vio el cliente»):
     *   qué líneas cobraría hoy el servidor a otro precio. Vacío en cualquier otro rechazo, que se lee como siempre.
     */
    /**
     * hz:ca384958:D3 (Codex r4 #1): crear la venta se detuvo en el aparato, antes de tocar la red (sin sucursal, sin sesión, sin
     * empleado o sin productos). Prueba de que el SERVIDOR no recibió nada: quien la crea borra su marca de «en duda». El texto es el de siempre.
     */
    class AltaSinSalir(message: String) : Exception(message)

    class ServerException(
        val code: Int,
        message: String,
        val cambiosDePrecio: List<CambioDePrecio> = emptyList(),
        /** El `code` del cuerpo de NUESTRA API (p. ej. `ORDER_CANCELLED_NO_NEW_CHARGE`); null si no vino. Hoy sólo lo llena el `/pay`. */
        val codigo: String? = null,
        /** hz:e0b12f00:D2: el permiso que pidió un 403 de NUESTRA API (`required`), p. ej. `orders:comp`. Lo llena crear la venta. */
        val requerido: String? = null,
        /**
         * hz:ca384958:D14: false = este 4xx NO es un «no» de NUESTRA API sobre la venta, y no dice que la orden no exista. Lo llena crear
         * la venta ([esRechazoDeLaApi]): 408/429, la página o el JSON de un intermediario (sin `X-Correlation-ID`) o el 409 que arma la
         * app tras un 201 sin la cortesía confirmada. Quien cobra conserva la llave y la creación sigue incierta. Los demás, true.
         */
        val rechazoDeLaApi: Boolean = true,
        /** D7 B (hz:ca384958:D7): el 409 `ORDER_TOTAL_CHANGED` de crear una venta con premio. null en cualquier otro rechazo. */
        val totalCambiado: com.avoqado.pos.pos.data.model.TotalCambiado? = null,
    ) : Exception(message)

    /**
     * 🔴 D2 v7, punto 7 (Codex r5 #2): el servidor contestó 2xx con un cuerpo de NUESTRA API que confirma el cobro y lo LOCAL
     * falló después (escribir el resultado Q15, leerlo). No es un error cancelable: quien la recibe lo trata como cobrado y
     * encolado con su misma llave. A propósito NO es `IOException`: no es «sin red» ni pasa por [isQueueableError].
     * Un 2xx que NO confirma el cobro ([ResultadoNoComprobado]) no es esto: sigue como hoy.
     */
    class CobroRegistradoSinGuardar(
        causa: Throwable,
        /**
         * 🔴 Codex r14 A5: lo que el servidor CONFIRMÓ que entró al cajón ([importeCobradoEnEfectivo]), ya comprobado. El respaldo lo
         * usa igual que el camino normal (cajón, pantalla y cambio). null = no se pudo leer: el total local, como antes.
         */
        val importeCobradoCents: Int? = null,
    ) : Exception(causa.message, causa)

    /**
     * Un 2xx cuyo cuerpo NO confirma el cobro (`ConciliacionDelCobro.evaluar` no lo dio por aplicado): puede venir de un portal
     * cautivo o un intermediario. Sigue como hoy (guarda Q15/H2 del 11-oct): la fila queda en la cola con «resultado no
     * comprobado», la pantalla muestra el error y nada entra al cajón. NO se convierte en [CobroRegistradoSinGuardar].
     */
    class ResultadoNoComprobado(causa: Throwable? = null) :
        IllegalStateException("El resultado del cobro está por confirmar. Se conservó para revisión; no vuelvas a cobrar.", causa)

    companion object {
        /** hz:f32fb920:D9: el 403 del cobro rápido, en llano. */
        const val COBRO_RECHAZADO_SIN_PERMISO = "No tienes permiso para cobrar esto. Pídele a un gerente que lo cobre o que te dé el permiso."

        private const val CODIGO_PRECIO_CAMBIADO = "ORDER_PRICE_CHANGED"

        /** hz:62375354:D2: pasado esto la cajera ya está cobrando; la revisión de la cita se cancela. */
        private const val ESPERA_DE_LA_REVISION_MS = 10_000L

        /**
         * Los cambios de precio de un rechazo al crear la orden. PURA. Sólo un 409 ESTRUCTURADO (`code == "ORDER_PRICE_CHANGED"`,
         * `details.priceChanges`) los trae; otro código, un proxy o basura dan lista vacía y el rechazo se lee como siempre. Un
         * renglón ilegible (sin producto o sin los dos precios) se salta, igual que iOS.
         */
        fun leerCambiosDePrecio(body: String): List<CambioDePrecio> {
            val raiz = runCatching { errorParserJson.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return emptyList()
            if ((raiz["code"] as? JsonPrimitive)?.contentOrNull != CODIGO_PRECIO_CAMBIADO) return emptyList()
            val lista = (raiz["details"] as? JsonObject)?.get("priceChanges") as? JsonArray ?: return emptyList()
            return lista.mapNotNull { runCatching { errorParserJson.decodeFromJsonElement(CambioDePrecio.serializer(), it) }.getOrNull() }
        }

        private const val CODIGO_TOTAL_CAMBIADO = "ORDER_TOTAL_CHANGED"

        /**
         * 🔴 DINERO. D7 B: el 409 `ORDER_TOTAL_CHANGED` al crear una venta con premio (pesos en el cuerpo, centavos en el modelo). PURA. Sólo
         * con ese `code` y los números legibles (`amountDue`, `stampReward`); otro código, un proxy o basura dan null y el rechazo se lee
         * como siempre. Un descuento o un precio ilegible se salta.
         */
        fun leerTotalCambiado(body: String): com.avoqado.pos.pos.data.model.TotalCambiado? = runCatching {
            val raiz = errorParserJson.parseToJsonElement(body) as? JsonObject ?: return null
            if ((raiz["code"] as? JsonPrimitive)?.contentOrNull != CODIGO_TOTAL_CAMBIADO) return null
            val d = raiz["details"] as? JsonObject ?: return null
            (d["amountDue"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it >= 0 } ?: return null
            val premio = d["stampReward"] as? JsonObject ?: return null
            val aplicado = (premio["applied"] as? JsonPrimitive)?.booleanOrNull ?: return null
            val premioCents = if (aplicado) {
                (premio["discount"] as? JsonPrimitive)?.doubleOrNull?.let { kotlin.math.round(it * 100).toInt() } ?: return null
            } else {
                null
            }
            fun texto(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            com.avoqado.pos.pos.data.model.TotalCambiado(
                premioAplicado = aplicado,
                premioCents = premioCents,
                motivoDelPremio = if (aplicado) null else texto(premio, "reason"),
                codigoDelPremio = if (aplicado) null else texto(premio, "code"),
                descuentos = ((d["discounts"] as? JsonArray) ?: JsonArray(emptyList())).mapNotNull { e ->
                    val o = e as? JsonObject ?: return@mapNotNull null
                    com.avoqado.pos.pos.data.model.DescuentoVigente(
                        id = texto(o, "id") ?: return@mapNotNull null,
                        name = texto(o, "name"),
                        type = texto(o, "type") ?: return@mapNotNull null,
                        value = (o["value"] as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null,
                        maxDiscountAmount = (o["maxDiscountAmount"] as? JsonPrimitive)?.doubleOrNull,
                    )
                },
                cambiosDePrecio = ((d["priceChanges"] as? JsonArray) ?: JsonArray(emptyList())).mapNotNull {
                    runCatching { errorParserJson.decodeFromJsonElement(CambioDePrecio.serializer(), it) }.getOrNull()
                },
            )
        }.getOrNull()

        private val idExtractorJson = Json { ignoreUnknownKeys = true }
        private val errorParserJson = Json { ignoreUnknownKeys = true }

        /**
         * Mismo molde que el `Json` compartido de la app (`NetworkModule`): SIN `coerceInputValues`, a propósito. Un
         * número que llega nulo (`"stampsEarned": null`) NO se vuelve 0 — con `stamped: true` eso pintaría «¡Completó
         * su tarjeta!» sin que fuera cierto—: la lectura entera se descarta y el renglón no sale.
         */
        private val selloJson = Json { ignoreUnknownKeys = true; isLenient = true }

        /**
         * El sello de la venta dentro de una respuesta del servidor: `data.loyalty` (attach) o `data` (consulta).
         * null si no viene (servidor viejo), si viene null, o si no se puede leer: el sello es un aviso y nunca
         * tumba la liga del cliente (la liga ya quedó en el servidor; decir que falló sería mentir).
         */
        internal fun leerSelloDeLaVenta(body: String, dentroDeLoyalty: Boolean): SaleStampOutcome? = runCatching {
            val data = selloJson.parseToJsonElement(body).jsonObject["data"] as? JsonObject
            val objeto = if (dentroDeLoyalty) data?.get("loyalty") as? JsonObject else data
            objeto?.let { selloJson.decodeFromJsonElement(SaleStampOutcome.serializer(), it) }
        }.getOrNull()

        fun isQueueableError(e: Throwable): Boolean {
            return e is java.net.UnknownHostException ||
                e is java.net.ConnectException ||
                e is java.net.SocketTimeoutException ||
                e is java.io.IOException
        }

        fun isQueueableHttpCode(code: Int): Boolean {
            return code >= 500
        }

        /**
         * ¿Este 4xx lo dijo NUESTRA API, o un intermediario del camino?
         *
         * 🔴 Un 4xx de la API es un rechazo de NEGOCIO y va a cuarentena. Pero un
         * 4xx de un portal cautivo, un proxy de plaza o un túnel caído NO dice
         * nada de la venta — y mandarlo a cuarentena marca un cobro legítimo como
         * fallido PERMANENTE, con un mensaje inventado ("la orden ya no existe").
         * El efectivo ya está en el cajón; la venta nunca llega al server y el
         * corte no cuadra al cierre.
         *
         * Reproducido en la T3 el 2026-08-09: con el túnel abajo, ngrok contestó
         * 404 y el cobro encolado murió con ese texto.
         *
         * `ConnectivityInterceptor.isServerDown` ya usaba este criterio para el
         * letrero de "sin conexión"; la cola de pagos no lo reusaba. Señales de
         * que la respuesta NO viene de la API:
         *  - trae `ngrok-error-code` (túnel de desarrollo caído)
         *  - el cuerpo es HTML (página de error de proxy/CDN/portal cautivo)
         *  - el cuerpo no es el JSON de error de la API
         * Más 408/429, que son transitorios por definición.
         */
        fun isTransient4xx(code: Int, contentType: String?, ngrokError: String?, body: String?): Boolean {
            if (code !in 400..499) return false
            if (code == 408 || code == 429) return true
            if (!ngrokError.isNullOrBlank()) return true
            val ct = contentType?.lowercase().orEmpty()
            if (ct.startsWith("text/html")) return true
            // Sin JSON parseable no hay forma de que sea un rechazo de la API.
            val trimmed = body?.trim().orEmpty()
            if (trimmed.isEmpty()) return true
            if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return true
            return false
        }

        /** [isTransient4xx] de una respuesta de Retrofit. `peek`: quien sigue puede leer el cuerpo otra vez. */
        fun esTransitorio(e: retrofit2.HttpException): Boolean = isTransient4xx(e.code(), e.response()?.errorBody()?.contentType()?.toString(),
            e.response()?.headers()?.get("ngrok-error-code"), e.response()?.errorBody()?.source()?.peek()?.readUtf8())

        /**
         * Rumbo A (hz:ca384958:D3): cómo se lee la respuesta de la cotización. PURA. 2xx = la cotización (`quote`). 5xx, 429 o lo que
         * contesta un intermediario = sin respuesta («Reintentar»); 502/504 cuentan como sin red. Otro 4xx = el «no» del alta, con su
         * mensaje y los precios que cambiaron (409 `ORDER_PRICE_CHANGED`).
         */
        fun leerCotizacion(code: Int, contentType: String?, ngrokError: String?, body: String): com.avoqado.pos.loyalty.data.ResultadoDeCotizacion {
            val sinRespuesta = com.avoqado.pos.loyalty.data.ResultadoDeCotizacion.SinRespuesta(sinRed = code == 502 || code == 504)
            if (code in 200..299) {
                return runCatching {
                    val raiz = errorParserJson.parseToJsonElement(body).jsonObject
                    val quote = (raiz["quote"] ?: raiz["data"])?.takeIf { it is JsonObject } ?: raiz
                    val r = errorParserJson.decodeFromJsonElement(com.avoqado.pos.loyalty.data.RespuestaDeCotizacion.serializer(), quote)
                    // Codex rumbo A r1 #8: `priceChanges` dentro de la cotización o junto a ella.
                    val junto = (raiz["priceChanges"] as? JsonArray)?.takeIf { quote !== raiz && r.priceChanges.isEmpty() }
                    com.avoqado.pos.loyalty.data.ResultadoDeCotizacion.Lista(junto?.let {
                        r.copy(priceChanges = errorParserJson.decodeFromJsonElement(kotlinx.serialization.builtins.ListSerializer(CambioDePrecio.serializer()), it))
                    } ?: r)
                }.getOrElse { sinRespuesta }
            }
            if (code !in 400..499 || code == 429 || isTransient4xx(code, contentType, ngrokError, body)) return sinRespuesta
            return com.avoqado.pos.loyalty.data.ResultadoDeCotizacion.Rechazo(
                mensaje = extractErrorMessage(body) ?: "No se pudo calcular el premio",
                cambiosDePrecio = leerCambiosDePrecio(body),
            )
        }

        /**
         * hz:ca384958:D14 (y Codex r5 #2 de D8/D9): ¿este 4xx al crear la venta lo contestó NUESTRA API? PURA. Además de [isTransient4xx]
         * pide `X-Correlation-ID`, que el SERVIDOR pone en CADA respuesta (`requestLogger.ts`; medido el 5-dic en local y en producción,
         * detrás de Cloudflare y Render): un intermediario que contesta 404 con SU propio JSON no la trae. Sólo un «sí» aquí es un «no»
         * sobre la venta; lo demás no prueba que la orden no exista (la respuesta del primer intento pudo perderse).
         */
        fun esRechazoDeLaApi(code: Int, contentType: String?, ngrokError: String?, correlationId: String?, body: String?): Boolean =
            code in 400..499 && code !in SIN_MIRAR_LA_LLAVE && !isTransient4xx(code, contentType, ngrokError, body) &&
                !correlationId.isNullOrBlank()

        /**
         * D14 (Codex r1 #1): 401 y 403 los contestan la sesión y los permisos de la ruta ANTES de que el SERVIDOR busque la venta por su
         * llave (`createOrderWithItems`): no dicen si la orden A existe. Si le quitaron el permiso a la cajera tras una respuesta perdida
         * y se lo devuelven, la misma llave recupera A en vez de crear B.
         */
        private val SIN_MIRAR_LA_LLAVE = setOf(401, 403)

        /** D14 (Codex r1 #2): lo que dice la cajera si la llave ya era de una venta que alguien canceló (ver [createOrder]). */
        const val VENTA_CANCELADA_CON_ESTA_LLAVE =
            "Esta venta se canceló desde otro lugar mientras se guardaba. Toca «Reintentar» para guardarla otra vez."

        /** D14: la orden que devolvió el SERVIDOR por la llave ya no se puede cobrar (cancelada o borrada). */
        fun ordenYaCancelada(status: String?): Boolean = status == "CANCELLED" || status == "DELETED"

        /**
         * Extracts paymentId from known mobile payment response shapes.
         *
         * Supported examples:
         * - { "data": { "id": "cuid..." } }                 // /mobile/.../fast
         * - { "payment": { "paymentId": "cuid..." } }       // /mobile/.../orders/:id/pay
         * - { "data": { "paymentId": "cuid..." } }          // backward-compatible
         */
        fun extractPaymentIdFromResponse(responseBody: String): String? {
            return try {
                val root = idExtractorJson.parseToJsonElement(responseBody).jsonObject
                val id = root["data"]?.jsonObject?.get("paymentId")?.jsonPrimitive?.contentOrNull
                    ?: root["data"]?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull
                    ?: root["data"]?.jsonObject?.get("payment")?.jsonObject?.get("paymentId")?.jsonPrimitive?.contentOrNull
                    ?: root["payment"]?.jsonObject?.get("paymentId")?.jsonPrimitive?.contentOrNull
                    ?: root["payment"]?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull
                    ?: root["paymentId"]?.jsonPrimitive?.contentOrNull
                id?.takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            }
        }

        /**
         * accessKey del recibo digital que ahora devuelve el pago en efectivo
         * (payCashOrder → payment.digitalReceipt.accessKey). Con él el cliente
         * arma la URL pública del recibo y dibuja el QR (pantalla del cliente +
         * recibo impreso), igual que en tarjeta. Busca en payment y data para
         * cubrir el pay de orden y el fast, sin romper si el server no lo manda.
         */
        fun extractReceiptAccessKeyFromResponse(responseBody: String): String? {
            return try {
                val root = idExtractorJson.parseToJsonElement(responseBody).jsonObject
                val key = root["payment"]?.jsonObject?.get("digitalReceipt")?.jsonObject?.get("accessKey")?.jsonPrimitive?.contentOrNull
                    ?: root["data"]?.jsonObject?.get("digitalReceipt")?.jsonObject?.get("accessKey")?.jsonPrimitive?.contentOrNull
                    ?: root["digitalReceipt"]?.jsonObject?.get("accessKey")?.jsonPrimitive?.contentOrNull
                key?.takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            }
        }

        /**
         * URL del recibo digital YA ARMADA por el backend
         * (payment.digitalReceipt.receiptUrl). Apunta al dashboard, que es la página
         * con calificación **y autofactura (CFDI)**.
         *
         * Antes sólo se leía el accessKey de arriba y la URL se reconstruía a mano
         * concatenando la base del API — y de una base de API sólo sale una URL de API,
         * así que el QR de todos los tickets llevaba a la página vieja, sin facturación.
         * Preferir SIEMPRE ésta; el accessKey queda como respaldo (ver `resolveReceiptUrl`).
         *
         * Mismos tres lugares que el accessKey, por el pay de orden y el fast.
         */
        fun extractReceiptUrlFromResponse(responseBody: String): String? {
            return try {
                val root = idExtractorJson.parseToJsonElement(responseBody).jsonObject
                val url = root["payment"]?.jsonObject?.get("digitalReceipt")?.jsonObject?.get("receiptUrl")?.jsonPrimitive?.contentOrNull
                    ?: root["data"]?.jsonObject?.get("digitalReceipt")?.jsonObject?.get("receiptUrl")?.jsonPrimitive?.contentOrNull
                    ?: root["digitalReceipt"]?.jsonObject?.get("receiptUrl")?.jsonPrimitive?.contentOrNull
                url?.takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Mensaje del aviso de inventario post-cobro (payment.inventoryWarning.message,
         * Square-parity). La primera frase del server SIEMPRE confirma que el cobro
         * quedó registrado; el resto dice qué stock quedó en negativo o sin descontar.
         * Español, listo para el toast ámbar. Mismos tres lugares que el recibo;
         * tolerante a que la respuesta no lo traiga (server viejo o sin faltantes).
         */
        fun extractInventoryWarningMessageFromResponse(responseBody: String): String? {
            return try {
                val root = idExtractorJson.parseToJsonElement(responseBody).jsonObject
                val message = root["payment"]?.jsonObject?.get("inventoryWarning")?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
                    ?: root["data"]?.jsonObject?.get("inventoryWarning")?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
                    ?: root["inventoryWarning"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
                message?.takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            }
        }

        /**
         * 🔴 DINERO. Saldo que le queda por cobrar a la ORDEN después de este
         * pago, tal como lo calculó el server (`payCashOrder`:
         * `remainingBalance = max(0, total - paidAmount)`, con la propina ya
         * neteada de los dos lados). Es la única fuente que conoce los pagos
         * que ESTE dispositivo no vio: otra caja, un link, un abono anterior.
         *
         * 🔴 **Llega en CENTAVOS, entero** — igual que `amount` y `tipAmount` de
         * esta misma respuesta, que también son centavos. **NO se multiplica por
         * 100.** (El primer corte del server mandó pesos; ese contrato nunca
         * llegó a producción, así que tampoco hay fallback al nombre viejo.)
         *
         * `null` = el server no lo mandó (versión vieja, o un camino que no
         * pasa por una orden): el cliente se queda con su aritmética local. `0`
         * NO es null: significa "ya no se debe nada" y es lo que cierra la venta.
         *
         * 🔴 Un valor NEGATIVO —sobrepago— se acota a 0, **no se descarta**:
         * descartarlo caería a la aritmética local del carrito, que es la fuente
         * MENOS autoritativa de las dos. "Ya no se debe nada" es la lectura
         * correcta de un saldo negativo.
         */
        fun extractRemainingBalanceCentsFromResponse(responseBody: String): Int? {
            return try {
                val root = idExtractorJson.parseToJsonElement(responseBody).jsonObject
                val centavos = root["payment"]?.jsonObject?.get("remainingBalanceCents")?.jsonPrimitive
                    ?: root["data"]?.jsonObject?.get("remainingBalanceCents")?.jsonPrimitive
                    ?: root["remainingBalanceCents"]?.jsonPrimitive
                // `doubleOrNull` sobre un string ("42") lo aceptaría; el saldo
                // tiene que llegar como NÚMERO o no se cree.
                if (centavos == null || centavos.isString) return null
                centavos.doubleOrNull
                    ?.takeIf { it.isFinite() }
                    ?.let { Math.round(it).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt() }
            } catch (_: Exception) {
                null
            }
        }

        /**
         * 🔴 DINERO. Estado de pago de la ORDEN después de este cobro
         * (`PENDING` · `PARTIAL` · `PAID`), tal como quedó en el server.
         *
         * Va de la mano de [extractRemainingBalanceCentsFromResponse] y existe
         * por una trampa concreta: el server tolera hasta un centavo antes de
         * dejar una orden PARTIAL, así que puede marcarla **PAID con
         * `remainingBalance` = 0.01**. Sin este dato, el cliente arrastraría un
         * "Saldo pendiente" de un centavo que ya nadie puede cobrar —la orden
         * está cerrada— y el cajero se quedaría atrapado con él.
         *
         * null = el server no lo mandó (versión vieja).
         */
        fun extractOrderPaymentStatusFromResponse(responseBody: String): String? {
            return try {
                val root = idExtractorJson.parseToJsonElement(responseBody).jsonObject
                val status = root["payment"]?.jsonObject?.get("orderPaymentStatus")?.jsonPrimitive?.contentOrNull
                    ?: root["data"]?.jsonObject?.get("orderPaymentStatus")?.jsonPrimitive?.contentOrNull
                    ?: root["orderPaymentStatus"]?.jsonPrimitive?.contentOrNull
                status?.takeIf { it.isNotBlank() }?.uppercase()
            } catch (_: Exception) {
                null
            }
        }

        private fun extractStrictNonNegativeCents(responseBody: String, field: String): Int? {
            return try {
                val root = idExtractorJson.parseToJsonElement(responseBody).jsonObject
                val value = root["payment"]?.jsonObject?.get(field)?.jsonPrimitive
                    ?: root["data"]?.jsonObject?.get(field)?.jsonPrimitive
                    ?: root[field]?.jsonPrimitive
                if (value == null || value.isString) return null
                value.doubleOrNull
                    ?.takeIf { it.isFinite() && it >= 0.0 }
                    ?.let { Math.round(it).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }
            } catch (_: Exception) {
                null
            }
        }

        /** Importe base que el server persistió en Payment.amount (centavos). */
        fun extractRecordedAmountCentsFromResponse(responseBody: String): Int? =
            extractStrictNonNegativeCents(responseBody, "amount")

        /** Propina que el server persistió en Payment.tipAmount (centavos). */
        fun extractRecordedTipCentsFromResponse(responseBody: String): Int? =
            extractStrictNonNegativeCents(responseBody, "tipAmount")

        /**
         * 🔴 Codex r10 #1: lo que de verdad entró al cajón por un cobro en efectivo CONFIRMADO. Una segunda caja pudo mover la orden
         * mientras se cobraba: el servidor recorta SÓLO el efectivo al saldo fresco y devuelve el importe y la propina que registró.
         * Con un servidor viejo (sin esos campos) o un payload imposible (que desbordaría Int), el total local, igual que iOS.
         * La comparten la pantalla (cambio, ticket) y la anotación del cajón ([SalidaDelApartado]): no existe dos veces.
         * Rappi: el retenido válido incluye también dinero de terceros y manda sobre el desglose de venta y propina.
         */
        fun importeCobradoEnEfectivo(recordedAmountCents: Int?, recordedTipCents: Int?, totalLocalCents: Int, cashRetainedCents: Int? = null): Int {
            cashRetainedCents?.takeIf { it >= 0 }?.let { return it }
            if (recordedAmountCents == null || recordedTipCents == null || recordedAmountCents < 0 || recordedTipCents < 0) return totalLocalCents
            val registrado = recordedAmountCents.toLong() + recordedTipCents.toLong()
            return if (registrado <= Int.MAX_VALUE.toLong()) registrado.toInt() else totalLocalCents
        }

        /** Cambio recalculado por el server después de releer la orden (centavos). */
        fun extractChangeCentsFromResponse(responseBody: String): Int? =
            extractStrictNonNegativeCents(responseBody, "changeCents")

        /** Lo que se queda en el cajón por este cobro (centavos enteros, `payment.cashRetainedCents`); null si no viene. */
        fun extractCashRetainedCentsFromResponse(responseBody: String): Int? =
            extractStrictNonNegativeCents(responseBody, "cashRetainedCents")

        /**
         * ¿Esta venta tiene que crear una ORDEN (y no un cobro suelto "fast")?
         *
         * 🔴 Una línea de promoción NO trae `productId` —la promoción es la
         * línea— pero sí es mercancía. Sin contarla, una venta de puras
         * promociones se rechazaba con "No hay productos válidos" y, sin red,
         * se encolaba como cobro FAST: el importe llegaba pero el combo no,
         * dejando la venta sin artículos y el inventario sin descontar.
         */
        fun hasProductItems(request: CreateOrderRequest): Boolean {
            return request.items.any { !it.productId.isNullOrBlank() || it.promotionRef != null }
        }

        /**
         * ¿Esta venta lleva ORDEN? Con mercancía, siempre. Sin ella (sólo «Otro importe»), si se cobra DIVIDIDA: la parte 1
         * crea la orden y las siguientes le abonan, como una venta con productos (D2 etapa 2, 27-oct). Una sola parte sigue
         * siendo cobro rápido. Deciden con ESTA regla crear la orden ([createOrder]) y la fila de la cola sin red
         * ([CashPaymentRepository]): así la parte guardada sin red se reproduce contra la misma orden por su `externalId`.
         * D5: también con cupón: un cobro rápido no tiene orden donde ligarlo y el cupón nunca contaría.
         * D2 (spec punto 15): y con el descuento del cliente: un cobro rápido no lleva descuento ni etiqueta ni PIN.
         */
        fun aceptaCrearOrden(request: CreateOrderRequest): Boolean =
            hasProductItems(request) ||
                (request.items.isNotEmpty() && !request.couponCode.isNullOrBlank()) ||
                (request.items.isNotEmpty() && request.splitType != null && request.splitType != "FULLPAYMENT") ||
                (request.items.isNotEmpty() && llevaDescuentoDelCliente(request)) ||
                // D4: `/fast` no lleva descuento ni etiqueta: con un descuento que pide aprobación, la venta crea su orden.
                (request.items.isNotEmpty() && llevaDescuentoDeCatalogo(request) && request.descuentoDeCatalogoPideAprobacion) ||
                // D6 y f998c8: tampoco lleva el descuento de cuenta ni su motivo: la venta crea su orden y el SERVIDOR los juzga y registra.
                (request.items.isNotEmpty() && request.discount > 0 && request.descuentoDeCuentaCreaOrden)

        /** D2: la etiqueta del descuento del cliente sólo viaja con monto (el SERVIDOR exige `montoCents == discount`). */
        private fun llevaDescuentoDelCliente(request: CreateOrderRequest): Boolean =
            request.discount > 0 && !request.descuentoDelClienteId.isNullOrBlank()

        /** D4: la etiqueta del descuento de cuenta del catálogo sólo viaja con importe (y nunca con la del cliente). */
        private fun llevaDescuentoDeCatalogo(request: CreateOrderRequest): Boolean =
            request.discount > 0 && !request.descuentoDeCatalogoId.isNullOrBlank() && !llevaDescuentoDelCliente(request)

        /**
         * El cuerpo EXACTO que viaja en `POST /mobile/venues/:id/fast`.
         *
         * 🔴 Vive aquí, y no dentro de [recordFastCashPayment], porque este JSON se
         * arma A MANO: es el único camino que de verdad se ejecuta, y por tanto el
         * único que un test puede probar. Agregar un campo a un modelo serializado
         * (que este endpoint no usa) ya dejó DOS veces un campo fuera del cobro real.
         *
         * `customerId` es ADITIVO y opcional: sin cliente el cuerpo queda **byte a
         * byte igual** al de siempre, que es el 99% de las ventas. En blanco vale
         * como venta anónima — el server también acepta `null` explícito, pero no
         * mandarlo es lo que preserva el contrato viejo intacto.
         */
        internal fun buildFastPaymentPayload(
            venueId: String,
            amount: Int,
            tip: Int,
            splitType: String,
            staffId: String,
            idempotencyKey: String,
            manualMethod: com.avoqado.pos.payment.domain.ManualPaymentMethod? = null,
            tenderType: com.avoqado.pos.payment.domain.TenderTypeOption? = null,
            customerId: String? = null,
            /** Redondeo de efectivo: el ajuste de caja (con signo) y su modo. Sólo viajan con `r ≠ 0`: sin él, el cuerpo es el de hoy. */
            cashRoundingCents: Int = 0,
            cashRoundingMode: String? = null,
            /** Varias cajas (hz:de3ca3e4:D1): `PRINCIPAL`, `NINGUNA` o el id de la caja del aparato al empezar. null = no viaja. */
            cajaDelCobro: String? = null,
            /** vc-r7 #2: la gaveta capturada al tocar, con el id del servidor. En blanco o de más de 64 no viaja (sería un 400). */
            cashDrawerSessionId: String? = null,
            /** hz:e37ffebf:D4: las estrellas que dio el cliente. null = no viaja ([campoDeLaCalificacion]). */
            rating: Int? = null,
            /** hz:f0195707:D2: quien recomendó a la clienta. El SERVIDOR lo registra con el cobro y nunca lo rechaza por él. null = no viaja. */
            referralCode: String? = null,
            /** hz:15ec4b14:D11: la tarjeta de esta venta que nadie sabe si pasó ([campoDeLaTarjetaPorConfirmar]). null = no viaja. */
            tarjetaPorConfirmar: String? = null,
        ): String = buildString {
            append("{")
            append("\"venueId\":\"$venueId\",")
            append("\"amount\":$amount,")
            append("\"tip\":$tip,")
            append("\"status\":\"COMPLETED\",")
            // Con un tipo del catálogo viaja la REFERENCIA {id, revision} y NO
            // `method`: el server los rechaza juntos y resuelve él la semántica.
            if (tenderType != null) {
                append("\"tenderTypeId\":\"${tenderType.id}\",")
                append("\"tenderRevision\":${tenderType.revision},")
            } else {
                append("\"method\":\"${manualMethod?.serverMethod ?: "CASH"}\",")
                manualMethod?.externalSource?.let { append("\"externalSource\":\"$it\",") }
            }
            append("\"splitType\":\"$splitType\",")
            append("\"staffId\":\"$staffId\",")
            append("\"source\":\"AVOQADO_ANDROID\",")
            append("\"idempotencyKey\":\"$idempotencyKey\"")
            customerId?.trim()?.takeIf { it.isNotEmpty() }?.let { append(",\"customerId\":\"$it\"") }
            cashDrawerSessionId?.takeIf { it.isNotBlank() && it.length <= 64 }?.let { append(",\"cashDrawerSessionId\":${JsonPrimitive(it)}") }
            append(camposDeRedondeo(cashRoundingCents, cashRoundingMode))
            append(campoDeLaCaja(cajaDelCobro))
            append(campoDeLaCalificacion(rating))
            referralCode?.takeIf { it.isNotBlank() }?.let { append(",\"referralCode\":${JsonPrimitive(it)}") }
            append(campoDeLaTarjetaPorConfirmar(tarjetaPorConfirmar))
            append("}")
        }

        /** `,"tarjetaPorConfirmar":"…"` si esta venta traía una tarjeta que nadie sabe si pasó; vacío si no. El SERVIDOR nunca rechaza por él. */
        internal fun campoDeLaTarjetaPorConfirmar(requestId: String?): String =
            requestId?.takeIf { it.isNotBlank() }?.let { ",\"tarjetaPorConfirmar\":${JsonPrimitive(it)}" }.orEmpty()

        /** Las estrellas del cliente como las lee el SERVIDOR: TEXTO de «1» a «5» (`/fast` rechaza un número). null = no viaja. */
        internal fun calificacionParaElServidor(rating: Int?): String? = rating?.takeIf { it in 1..5 }?.toString()

        /** `,"reviewRating":"4"` si el cliente calificó; vacío si no (el cuerpo queda byte a byte como antes). */
        internal fun campoDeLaCalificacion(rating: Int?): String =
            calificacionParaElServidor(rating)?.let { ",\"reviewRating\":\"$it\"" }.orEmpty()

        /** `,"cajaDelCobro":"…"` si se conoce la caja del aparato; vacío si no (el cuerpo queda byte a byte como hoy). */
        internal fun campoDeLaCaja(cajaDelCobro: String?): String =
            cajaDelCobro?.takeIf { it.isNotBlank() }?.let { ",\"cajaDelCobro\":${JsonPrimitive(it)}" }.orEmpty()

        /** `,"cashRoundingCents":8,"cashRoundingMode":"UP"` con `r ≠ 0` y modo; vacío si no (el cuerpo queda byte a byte como hoy). */
        internal fun camposDeRedondeo(cashRoundingCents: Int, cashRoundingMode: String?): String =
            if (cashRoundingCents == 0 || cashRoundingMode.isNullOrBlank()) ""
            else ",\"cashRoundingCents\":$cashRoundingCents,\"cashRoundingMode\":${JsonPrimitive(cashRoundingMode)}"

        /**
         * El ajuste de caja que el SERVIDOR dice que registró (`cashRoundingCents`, entero CON signo, en `payment`, `data` o la raíz).
         * null = no vino (servidor viejo) o no es un entero.
         */
        fun extractCashRoundingCentsFromResponse(responseBody: String): Int? = try {
            val root = idExtractorJson.parseToJsonElement(responseBody).jsonObject
            val value = root["payment"]?.jsonObject?.get("cashRoundingCents")?.jsonPrimitive
                ?: root["data"]?.jsonObject?.get("cashRoundingCents")?.jsonPrimitive
                ?: root["cashRoundingCents"]?.jsonPrimitive
            value?.takeIf { !it.isString }?.content?.let { runCatching { java.math.BigDecimal(it).intValueExact() }.getOrNull() }
        } catch (_: Exception) {
            null
        }

        /** Se mandó un ajuste y el éxito no lo trae: no se pierde en silencio (el gerente lo ve en la conciliación). */
        internal fun avisarSiNoSeRegistroElRedondeo(enviadoCents: Int, responseBody: String, llave: String) {
            if (enviadoCents != 0 && extractCashRoundingCentsFromResponse(responseBody) == null) {
                Log.w("💵", "⚠️ redondeo no registrado ($llave): se mandó $enviadoCents ¢ y el servidor no lo devolvió")
            }
        }

        /**
         * Qué pasó con el cliente de esta venta rápida (`data.customerLink` del server).
         *
         * Devuelve el texto a PINTAR o null. El cobro fue exitoso en todos los casos:
         * esto es un AVISO ámbar, nunca un error y nunca un motivo para volver a cobrar.
         * `LINKED` y `NOT_REQUESTED` son el camino feliz y no avisan nada; el resto
         * (`NOT_FOUND`, `CONFLICT`, `UNVERIFIED`) traen el texto ya en español.
         *
         * Se exige que el `status` NO sea uno de los dos felices además de que haya
         * texto: si algún día el server añade un status nuevo con warning, se pinta;
         * si añade un texto en el camino feliz, no molesta al cajero.
         */
        fun extractCustomerLinkWarningFromResponse(responseBody: String): String? {
            return try {
                val root = idExtractorJson.parseToJsonElement(responseBody).jsonObject
                val link = root["payment"]?.jsonObject?.get("customerLink")?.jsonObject
                    ?: root["data"]?.jsonObject?.get("customerLink")?.jsonObject
                    ?: root["customerLink"]?.jsonObject
                    ?: return null
                val status = link["status"]?.jsonPrimitive?.contentOrNull?.uppercase()
                if (status == "LINKED" || status == "NOT_REQUESTED") return null
                link["warning"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            } catch (e: Exception) {
                // Tragarse la excepción es correcto —un aviso jamás puede tumbar un cobro
                // ya registrado— pero callarse NO: si el server cambia la forma de
                // `customerLink`, el POS deja de avisar y no queda ni rastro de por qué.
                Log.w("💵", "No se pudo leer customerLink de la respuesta: ${e.message}")
                null
            }
        }

        internal fun buildCreateOrderPayload(
            request: CreateOrderRequest,
            staffId: String,
            customerId: String? = null,
            source: String = "AVOQADO_ANDROID",
            orderType: String = "TAKEOUT",
            externalId: String? = null,
            /**
             * Premio de cartilla a aplicar EN LA CREACIÓN.
             *
             * 🔴 Va aquí y no en una segunda llamada porque el POS cobra el total que
             * devuelve ESTA respuesta (`adoptarTotalDelServer`). Con dos llamadas
             * quedaría una ventana con la cuenta al total completo, y si el cobro entra
             * ahí el cliente paga de más.
             *
             * ADITIVO: sin premio el cuerpo queda byte a byte igual al de siempre, que
             * es el 99% de las ventas.
             */
            stampRewardId: String? = null,
            /** Cuánto descontó la caja por el premio al cobrar (centavos). Ver `stampRewardExpectedDiscount` en el servidor. */
            stampRewardExpectedDiscount: Int? = null,
            /**
             * Ronda 1, C3: manda el esperado `0` en vez de omitirlo. Sólo el cobro con saldo de regalo: ahí el 0 significa «la pantalla
             * muestra el total SIN descontar el premio» y el SERVIDOR contesta el 409 con el monto real ANTES de debitar (sin él, el 422
             * «el saldo no paga de más» se repite). Las demás rutas lo omiten como siempre.
             */
            stampRewardExpectedZeroExplicit: Boolean = false,
            /** Sólo la cola sin red y la reserva del efectivo: «la venta ya ocurrió», el servidor nunca la rechaza por precio. */
            isOfflineReplay: Boolean = false,
            /** hz:e37ffebf:D4: las estrellas del cliente, sólo donde la venta y su cobro van juntos (saldo de regalo y máquina de efectivo). */
            rating: Int? = null,
            /** Epoch ms del aparato al CAPTURAR la venta (una sola vez). Viaja sólo con [isOfflineReplay]. */
            createdAtLocal: Long? = null,
            /** hz:20d9a92c:D1: quién tenía la sesión al CAPTURAR la venta. Viaja sólo con [isOfflineReplay]: la puede subir otra persona. */
            operadorId: String? = null,
            /**
             * El precio de cada extra que vio el cliente (`displayedModifierPrices`) en los renglones con `catalogAt`: el SERVIDOR lo respeta
             * con la misma regla que el del producto. Lo pide quien arma el pedido: el alta de Cobrar ([createOrder]; con premio, sólo cuando
             * lo dice [CreateOrderRequest.preciosDeExtras], hz:ca384958:D7) y su fila sin red, que ya no se puede rechazar por precio
             * (hz:nube0000:nba5c5af). «Pagar después», la máquina de efectivo y el saldo de regalo sin combo cotizado no lo mandan: ese último
             * no lee los precios de un rechazo y repetiría el mismo.
             */
            preciosDeExtras: Boolean = false,
            /** Fase 2 (hz:ca384958:D3): la versión del premio que leyó el escaneo, SÓLO si es combo (`versionSiEsCombo`). */
            stampRewardVersion: String? = null,
            /** Fase 2: con un combo en efectivo, lo recibido para que el SERVIDOR no cree la venta si no alcanza (S4). */
            stampRewardCash: EfectivoDelCombo? = null,
            /** Fase 2: «Usar sin …» vigente, una entrada por parte dejada fuera (S5). Sólo con el importe confirmado. */
            stampRewardSkipParts: List<com.avoqado.pos.loyalty.data.ParteQueSeSalta>? = null,
        ): String {
            return buildJsonObject {
                put(
                    "items",
                    buildJsonArray {
                        request.items.forEach { item ->
                            add(
                                buildJsonObject {
                                    val promotionRef = item.promotionRef
                                    val productId = item.productId?.takeIf { it.isNotBlank() }
                                    if (promotionRef != null) {
                                        // 🔴 Una promoción viaja SOLA. El server rechaza con 400
                                        // ("un item no puede ser producto y promoción a la vez")
                                        // cualquier item que traiga promotionRef Y productId, name
                                        // o unitPrice — y `unitPrice: 0` cuenta como precio. Ni la
                                        // cantidad se manda: el motor cobra UNA instancia por ref.
                                        put(
                                            "promotionRef",
                                            buildJsonObject {
                                                put("promotionId", promotionRef.promotionId)
                                                put("promotionInstanceId", promotionRef.promotionInstanceId)
                                                promotionRef.addedAt?.let { put("addedAt", it) }
                                                put(
                                                    "selections",
                                                    buildJsonArray {
                                                        promotionRef.selections.forEach { selection ->
                                                            add(
                                                                buildJsonObject {
                                                                    put("groupId", selection.groupId)
                                                                    put("optionId", selection.optionId)
                                                                    // Llave presente (aunque `[]`) = el SERVIDOR revisa los extras; ausente = como antes.
                                                                    selection.modifierIds?.let { ids ->
                                                                        put("modifierIds", buildJsonArray { ids.forEach { id -> add(JsonPrimitive(id)) } })
                                                                    }
                                                                    selection.serviceCourse?.let { course ->
                                                                        put("serviceCourse", buildJsonObject {
                                                                            put("id", course.id)
                                                                            put("label", course.label)
                                                                            put("kind", course.kind)
                                                                            course.preparationVersion?.let { put("preparationVersion", it) }
                                                                            course.sortOrder?.let { put("sortOrder", it) }
                                                                        })
                                                                    }
                                                                },
                                                            )
                                                        }
                                                    },
                                                )
                                            },
                                        )
                                    } else if (productId != null) {
                                        put("productId", productId)
                                        // Venta por peso: quantity SIEMPRE 1 y el peso (kg) viaja en
                                        // weightQuantity; el server recalcula el total desde el
                                        // precio/kg. Se omite weightQuantity en líneas normales.
                                        val weightQuantity = item.weightQuantity
                                        if (weightQuantity != null) {
                                            put("quantity", 1)
                                            put("weightQuantity", weightQuantity)
                                        } else {
                                            put("quantity", item.quantity)
                                        }

                                        val modifierIds = item.modifiers
                                            .map { it.modifierId }
                                            .filter { it.isNotBlank() }
                                        if (modifierIds.isNotEmpty()) {
                                            put(
                                                "modifierIds",
                                                buildJsonArray {
                                                    modifierIds.forEach { add(JsonPrimitive(it)) }
                                                },
                                            )
                                        }
                                        // D40: la nota de cada parte. Sólo con notas (sin ellas el cuerpo queda byte a byte como antes);
                                        // la cola sin red guarda este mismo JSON antes de tocar la red.
                                        item.modifierNotes?.filterKeys { it in modifierIds }?.takeIf { it.isNotEmpty() }?.let { notas ->
                                            put("modifierNotes", buildJsonObject { notas.forEach { (id, nota) -> put(id, nota) } })
                                        }
                                        // El precio de catálogo que vio el cliente y la hora de ese catálogo: sólo juntos.
                                        val displayed = item.displayedUnitPrice
                                        val horaDelCatalogo = item.catalogAt
                                        if (displayed != null && horaDelCatalogo != null) {
                                            put("displayedUnitPrice", displayed)
                                            put("catalogAt", horaDelCatalogo)
                                            item.preciosDeExtrasQueVioElCliente().takeIf { preciosDeExtras && it.isNotEmpty() }?.let { extras ->
                                                put("displayedModifierPrices", buildJsonObject { extras.forEach { (id, cents) -> put(id, cents) } })
                                            }
                                        }
                                        // D12: el «Ajuste de precio» (la cola sin red arma el pedido por aquí también).
                                        item.adjustedUnitPrice?.takeIf { !item.isCortesia }?.let { put("adjustedUnitPrice", it) }
                                        // hz:3d4be3d8:D3: el descuento automático que vio el cliente; nunca junto a otra rebaja del renglón.
                                        item.autoDiscount
                                            ?.takeIf { !item.isCortesia && item.discountId.isNullOrBlank() && item.adjustedUnitPrice == null }
                                            ?.let { put("autoDiscount", buildJsonObject { put("firma", it.firma); put("addedAt", it.addedAt) }) }
                                        // hz:2eb4740a:D14: siempre, también con cortesía u otra rebaja: por debajo se decide igual.
                                        item.addedAt?.let { put("addedAt", it) }
                                        item.removedAutoDiscounts?.let { ids -> put("removedAutoDiscounts", JsonArray(ids.map { JsonPrimitive(it) })) }
                                    } else {
                                        // Custom amount line item (e.g. "Otro importe")
                                        put("name", item.name)
                                        put("quantity", item.quantity)
                                        put("unitPrice", item.unitPrice)
                                    }

                                    if (promotionRef == null) {
                                        // 🔴 D7 v16 (r17 #2): lo que valía el renglón para el cliente, sólo junto con el total que se revisa; nunca en
                                        // la cola (esa venta ya ocurrió). El SERVIDOR rechaza la venta si valora distinto un renglón aunque la suma cuadre.
                                        if (request.stampRewardExpectedTotal != null && !isOfflineReplay && !item.isCortesia) {
                                            item.lineaQueVioElCliente?.let { put("displayedLineTotal", it) }
                                        }
                                        if (item.isCortesia) {
                                            put("isCortesia", true)
                                            item.cortesiaReason?.trim()?.takeIf { it.isNotEmpty() }?.let { put("cortesiaReason", it) }
                                        }
                                        item.externalId?.let { put("externalId", it) }
                                        item.serviceCourse?.let { course ->
                                            put("serviceCourse", buildJsonObject {
                                                put("id", course.id); put("label", course.label); put("kind", course.kind)
                                                course.preparationVersion?.let { put("preparationVersion", it) }
                                                course.sortOrder?.let { put("sortOrder", it) }
                                            })
                                        }
                                        item.note
                                            ?.trim()
                                            ?.takeIf { it.isNotEmpty() }
                                            ?.let { put("notes", it) }
                                        // 🔴 El descuento de la línea. MEDIDO EN HARDWARE
                                        // (D3, 2026-08-17): sin esta llave el POS cobraba
                                        // $169.00 y el server registraba la orden en $174.00
                                        // —`discountAmount` en 0 y sin `appliedDiscountId`—,
                                        // así que la orden quedaba PARTIAL, corta por $5.00,
                                        // y el arqueo del día no cerraba.
                                        //
                                        // `OrderItemRequest.discountId` se llenaba desde
                                        // `CartItem.itemDiscountId` y se tiraba AQUÍ: este
                                        // payload se arma a mano y nunca lo escribía. Afecta
                                        // igual al descuento manual del cajero — es
                                        // preexistente, no lo introdujo el upsell.
                                        //
                                        // Va sólo en líneas sin promoción: una promoción
                                        // viaja SOLA y su precio lo resuelve el motor.
                                        item.discountId
                                            ?.takeIf { !item.isCortesia && it.isNotBlank() }
                                            ?.let { put("discountId", it) }
                                        // f998c8: el motivo del descuento o del ajuste de la línea (la cola sin red también arma por aquí).
                                        item.discountReason?.takeIf { !item.isCortesia && it.isNotBlank() }?.let { put("discountReason", it) }
                                        item.discountReasonComment
                                            ?.takeIf { !item.isCortesia && it.isNotBlank() && !item.discountReason.isNullOrBlank() }
                                            ?.let { put("discountReasonComment", it) }
                                    }
                                },
                            )
                        }
                    },
                )
                put("staffId", staffId)
                put("orderType", orderType)
                put("source", source)
                externalId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("externalId", it) }
                put("subtotal", request.subtotal)
                put("tip", request.tip)
                put("total", request.total)
                if (request.discount > 0) {
                    put("discount", request.discount)
                    // hz:e0b12f00:D2: «esta app pide el PIN de gerente antes de mandar un descuento de cuenta que regala». Sólo a ella le
                    // exige el SERVIDOR `orders:comp` en línea (una app vieja, no). ADITIVO: sin descuento de cuenta el cuerpo no cambia.
                    put("cortesiaDeCuentaConPin", true)
                }
                // D2: ese descuento es el del cliente. La etiqueta dice de quién y cuánto (= `discount`); el PIN del gerente va en el
                // CUERPO, nunca en `X-Permission-Override` ni en la llave. ADITIVO: sin etiqueta el cuerpo queda byte a byte igual.
                if (llevaDescuentoDelCliente(request)) {
                    put("descuentoDelCliente", buildJsonObject {
                        put("discountId", request.descuentoDelClienteId)
                        put("montoCents", request.discount)
                    })
                }
                // D2 y D6 (Codex r2 #2): el PIN del descuento del cliente o el del descuento de cuenta libre, siempre en el CUERPO.
                request.autorizacionDelDescuento?.takeIf { it.isNotBlank() }?.let { put("autorizacionDelDescuento", it) }
                // D21: el carrito que pidió ese PIN (el SERVIDOR sólo lo gasta para él). Sólo junto al PIN; si no, el cuerpo no cambia.
                if (!request.autorizacionDelDescuento.isNullOrBlank()) request.ventaDelDescuento?.takeIf { it.isNotBlank() }?.let { put("ventaDelDescuento", it) }
                // D4: el descuento de cuenta del catálogo. Sólo etiqueta (el SERVIDOR revisa su aprobación): el importe sigue siendo `discount`.
                // ADITIVO: sin él el cuerpo queda byte a byte igual.
                if (llevaDescuentoDeCatalogo(request)) put("descuentoDeCatalogoId", request.descuentoDeCatalogoId)
                // f998c8: el motivo del descuento de la cuenta, sólo con importe. ADITIVO: sin motivo el cuerpo queda byte a byte igual.
                if (request.discount > 0) {
                    request.orderDiscountReason?.takeIf { it.isNotBlank() }?.let { motivo ->
                        put("orderDiscountReason", motivo)
                        request.orderDiscountReasonComment?.takeIf { it.isNotBlank() }?.let { put("orderDiscountReasonComment", it) }
                    }
                }
                // D5. ADITIVO: sin cupón el cuerpo queda byte a byte igual.
                request.couponCode?.takeIf { it.isNotBlank() }?.let { put("couponCode", it) }
                // hz:f0195707:D2. ADITIVO: quien recomendó a la clienta. El SERVIDOR lo registra al crear la venta (con `customerId` y
                // `staffId`); al repetirla con la misma llave no duplica y, si el código cambió, gana el último. Vacío = se quitó.
                request.referralCode?.let { put("referralCode", it) }
                customerId?.takeIf { it.isNotBlank() }?.let { put("customerId", it) }
                // «Pagar después» como Toast (founder 26-oct): el método con el que nace la cuenta. El SERVIDOR sólo cuenta como
                // deuda del cliente lo que llega con `PAY_LATER` (`CartViewModel.createPayLaterOrder`); con otro método, un cobro
                // con tarjeta que falla no es fiado. El modelo siempre lo tuvo y el cuerpo armado a mano lo tiraba.
                request.paymentMethod.takeIf { it.isNotBlank() }?.let { put("paymentMethod", it) }
                stampRewardId?.takeIf { it.isNotBlank() }?.let {
                    put("stampRewardId", it)
                    // 🔴 «Esta caja resta el premio de lo que cobra.» Sin esto el servidor lo
                    // ignora: es el candado que impide que una caja vieja (≤ 2.19.1, que
                    // cobraba el precio completo) queme el premio.
                    put("stampRewardAware", true)
                    // Tarjeta de sellos fase 1 (hz:ca384958:D2): «esta caja estima el premio con su PARTE» (el café, no lo más
                    // caro). El servidor calcula igual y EXIGE lo que la caja descontó: otro monto ⇒ no aplica el premio y avisa cuánto
                    // descuenta ahora. Sin la marca, calcula como siempre. Viaja con el id del premio, también en la venta con saldo.
                    put("stampRewardPartsAware", true)
                    // Fase 2 (hz:ca384958:D3): «esta caja entiende el premio combo». Sin la marca el SERVIDOR no canjea un combo
                    // («Actualiza la app para canjear este premio»); un premio de una parte sigue igual.
                    put("stampRewardComboAware", true)
                    stampRewardVersion?.takeIf { it.isNotBlank() }?.let { put("stampRewardVersion", it) }
                    stampRewardCash?.let { e ->
                        put("stampRewardCash", buildJsonObject {
                            put("receivedCents", e.receivedCents)
                            put("tipCents", e.tipCents)
                            put("roundingMode", e.roundingMode)
                        })
                    }
                    // Si el servidor no lo confirma igual (pasa al reconectar una venta cobrada sin red),
                    // lo deja en la bitácora en vez de dejar la cuenta debiendo en silencio.
                    stampRewardExpectedDiscount?.takeIf { d -> d > 0 || (d == 0 && stampRewardExpectedZeroExplicit) }
                        ?.let { d ->
                            put("stampRewardExpectedDiscount", d)
                            // Fase 2 (S5): lo que el cliente decidió no llevarse; nunca sin el importe que la caja confirmó (r6 #9).
                            stampRewardSkipParts?.takeIf { d > 0 && it.isNotEmpty() }?.let { partes ->
                                put("stampRewardSkipParts", kotlinx.serialization.json.buildJsonArray {
                                    partes.forEach { p ->
                                        add(buildJsonObject {
                                            p.productId?.let { put("productId", it) } ?: p.categoryId?.let { put("categoryId", it) }
                                        })
                                    }
                                })
                            }
                        }
                    // D7 (hz:ca384958:D7): el total que vio el cliente. Si el SERVIDOR calcula otro, no crea nada y contesta 409
                    // `ORDER_TOTAL_CHANGED`. Nunca en la cola: esa venta ya ocurrió.
                    request.stampRewardExpectedTotal?.takeIf { it >= 0 && !isOfflineReplay }?.let { put("stampRewardExpectedTotal", it) }
                }
                request.splitType?.let { put("splitType", it) }
                request.note?.trim()?.takeIf { it.isNotEmpty() }?.let { put("note", it) }
                request.reservationId?.takeIf { it.isNotBlank() }?.let { put("reservationId", it) }
                request.personasDeLaCita?.takeIf { !request.reservationId.isNullOrBlank() }?.let { put("personasDeLaCita", it) }
                if (isOfflineReplay) {
                    put("isOfflineReplay", true)
                    createdAtLocal?.let { put("createdAtLocal", it) }
                    operadorId?.takeIf { it.isNotBlank() }?.let { put("operadorId", it) }
                }
                calificacionParaElServidor(rating)?.let { put("reviewRating", it) }
            }.toString()
        }

        /**
         * B3 (IVA B2b): lo que ve el cajero cuando el servidor rechaza un cobro — su `message` («Esta cuenta está cancelada,
         * abre una nueva.»), igual que en iOS; si el cuerpo no lo trae (un proxy), el texto de siempre.
         */
        fun mensajeDelRechazo(code: Int, body: String): String = extractErrorMessage(body) ?: "Error al registrar pago ($code)"

        /** hz:e0b12f00:D2: el `required` de un 403 de permisos de nuestra API; null en cualquier otro caso. PURA. */
        fun permisoRequerido(code: Int, body: String): String? = if (code != 403) null else runCatching {
            errorParserJson.parseToJsonElement(body).jsonObject["required"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        }.getOrNull()

        /** El `code` de un rechazo de nuestra API (`{"message":…,"code":…}`); null sin él o si el cuerpo no es JSON. PURA. */
        fun codigoDelRechazo(body: String): String? = runCatching {
            errorParserJson.parseToJsonElement(body).jsonObject["code"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        }.getOrNull()

        /**
         * Cómo se lee la respuesta al crear una cuenta de «Pagar después». PURA. Un 2xx sólo es la cuenta si trae `order.id`
         * (R2-1): la página 200 de un portal no prueba nada y la fila sigue con su llave. El total va en pesos y se compara en
         * centavos; ilegible ⇒ null («importe desconocido»), nunca otra llave.
         *
         * hz:77672fb6:D3: un 4xx sólo es [DesenlacePagarDespues.Rechazada] si lo contestó NUESTRA API, con su `X-Correlation-ID`, como al
         * crear la venta ([esRechazoDeLaApi]). El 404 en JSON de un intermediario no dice que la cuenta no exista (la respuesta del primer
         * intento pudo perderse): queda pendiente con su llave y la duda. El 403 queda como hoy, con o sin marca (Codex D3 r1 #3): la fila
         * lo resuelve preguntando por la llave (`PayLaterQueue.trasElRechazo`), y un 403 en JSON que se reintentara abriría el aviso
         * global de permisos (`ForbiddenInterceptor`) en cada pasada.
         */
        fun leerPagarDespues(code: Int, contentType: String?, ngrokError: String?, correlationId: String?, body: String): DesenlacePagarDespues {
            if (code in 200..299) {
                val raiz = runCatching { errorParserJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
                val orden = (raiz?.get("data") as? JsonObject) ?: (raiz?.get("order") as? JsonObject)
                val id = (orden?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
                    ?: return DesenlacePagarDespues.Pendiente("Respuesta $code sin cuenta")
                val total = (orden["total"] as? JsonPrimitive)?.content?.toBigDecimalOrNull()
                    ?.movePointRight(2)?.setScale(0, java.math.RoundingMode.HALF_UP)?.toInt()?.takeIf { it >= 0 }
                val datos = runCatching { errorParserJson.decodeFromJsonElement(OrderData.serializer(), orden) }.getOrNull()
                return DesenlacePagarDespues.Creada(id, total, datos)
            }
            val mensaje = ServerErrorText.humanize(extractErrorMessage(body), "Error al crear orden ($code)")
            if (code == 401) return DesenlacePagarDespues.SesionVencida(mensaje)
            // 5xx, una redirección que no se siguió, 408/429 o un intermediario: nada de eso dice algo de la cuenta.
            if (code !in 400..499 || isTransient4xx(code, contentType, ngrokError, body) || (code != 403 && correlationId.isNullOrBlank())) {
                return DesenlacePagarDespues.Pendiente("Error $code")
            }
            return DesenlacePagarDespues.Rechazada(code, mensaje, leerCambiosDePrecio(body), codigoDelRechazo(body))
        }

        /**
         * D9: la respuesta de cerrar la llave. PURA. Sólo un 200 JSON de la API cuenta: `released: true` ⇒ [CierreDeLlave.Cerrada];
         * `released: false` con `order.id` ⇒ [CierreDeLlave.Existe]. Todo lo demás (también la página 200 de un portal) ⇒ NoSeSabe.
         */
        fun leerCierreDeLlave(code: Int, contentType: String?, ngrokError: String?, body: String): CierreDeLlave {
            if (code != 200 || ngrokError != null || contentType?.contains("json", ignoreCase = true) != true) return CierreDeLlave.NoSeSabe
            val raiz = runCatching { errorParserJson.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return CierreDeLlave.NoSeSabe
            val liberada = (raiz["released"] as? JsonPrimitive)?.takeIf { !it.isString }?.content
            if (liberada == "true") return CierreDeLlave.Cerrada
            if (liberada != "false") return CierreDeLlave.NoSeSabe
            val orden = raiz["order"] as? JsonObject
            val id = (orden?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
                ?: return CierreDeLlave.NoSeSabe
            val total = (orden["total"] as? JsonPrimitive)?.content?.toBigDecimalOrNull()
                ?.movePointRight(2)?.setScale(0, java.math.RoundingMode.HALF_UP)?.toInt()?.takeIf { it >= 0 }
            val otroCliente = (orden["otherCustomer"] as? JsonObject)?.let {
                runCatching { errorParserJson.decodeFromJsonElement(DeOtroCliente.serializer(), it) }.getOrNull()
            }
            return CierreDeLlave.Existe(id, total, otroCliente)
        }

        private fun extractErrorMessage(responseBody: String): String? {
            return try {
                val root = errorParserJson.parseToJsonElement(responseBody).jsonObject
                root["message"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Cómo se lee la respuesta del DELETE de una orden. PURA, para poder fijar cada caso.
         *
         * 🔴 El 4xx de un INTERMEDIARIO (túnel caído, portal cautivo, proxy de plaza) no dice nada
         * de la orden: se lee como falta de red, nunca como «la orden ya no existe». Leerlo al
         * revés cerraría la intención de cancelar sin haber cancelado nada — el mismo defecto que
         * ya costó una venta encolada muerta con el texto «la orden ya no existe».
         */
        fun leerCancelacionDeOrden(
            code: Int,
            contentType: String?,
            ngrokError: String?,
            body: String?,
        ): ResultadoDeCancelarOrden {
            if (code in 200..299) return ResultadoDeCancelarOrden.Cancelada
            if (code >= 500) return ResultadoDeCancelarOrden.ErrorDeServidor(code)
            if (isTransient4xx(code, contentType, ngrokError, body)) return ResultadoDeCancelarOrden.SinRed

            val root = runCatching { errorParserJson.parseToJsonElement(body.orEmpty()).jsonObject }.getOrNull()
            val codigo = root?.get("code")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val mensaje = root?.get("message")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            if (codigo == CancelacionDeCobro.ORDER_CANCEL_BLOCKED_BY_TERMINAL_CHARGE) {
                val requestId = root["details"]?.jsonObject?.get("requestId")?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
                return ResultadoDeCancelarOrden.BloqueadaPorCobro(requestId, mensaje)
            }
            if (code == 404) return ResultadoDeCancelarOrden.NoExiste
            return ResultadoDeCancelarOrden.RechazoDeNegocio(code, codigo, mensaje)
        }
    }

    suspend fun createOrder(
        request: CreateOrderRequest,
        staffId: String,
        customerId: String? = null,
        orderType: String = "TAKEOUT",
        externalId: String = java.util.UUID.randomUUID().toString(),
        stampRewardId: String? = null,
        stampRewardExpectedDiscount: Int? = null,
        capturedVenueId: String? = null,
        /**
         * hz:e0b12f00:D2: el token del PIN de gerente para un descuento de cuenta que regala. Esta llamada es `FAIL_FAST` (el interceptor
         * no abre el teclado ni toma el token aquí), así que viaja a mano en `X-Permission-Override`. null = no se manda nada.
         */
        permisoDeGerente: String? = null,
        /** Fase 2: ver [buildCreateOrderPayload]. */
        stampRewardVersion: String? = null,
        stampRewardCash: EfectivoDelCombo? = null,
        stampRewardSkipParts: List<com.avoqado.pos.loyalty.data.ParteQueSeSalta>? = null,
    ): Result<CreateOrderResponse> {
        if (capturedVenueId != null && capturedVenueId.isBlank()) return Result.failure(AltaSinSalir("No venue"))
        val venueId = capturedVenueId ?: secureStorage.venueId ?: return Result.failure(AltaSinSalir("No venue selected"))
        val token = secureStorage.accessToken ?: return Result.failure(AltaSinSalir("Not authenticated"))
        if (staffId.isBlank()) return Result.failure(AltaSinSalir("No staff"))

        if (!aceptaCrearOrden(request)) {
            return Result.failure(AltaSinSalir("No hay productos válidos para crear la orden"))
        }

        Log.d("📦", "Creating order for venue: $venueId, total: ${request.total}")

        return try {
            val payload = buildCreateOrderPayload(
                request = request,
                staffId = staffId,
                customerId = customerId,
                orderType = orderType,
                externalId = externalId,
                stampRewardId = stampRewardId,
                stampRewardExpectedDiscount = stampRewardExpectedDiscount,
                preciosDeExtras = stampRewardId == null || request.preciosDeExtras,
                stampRewardVersion = stampRewardVersion,
                stampRewardCash = stampRewardCash,
                stampRewardSkipParts = stampRewardSkipParts,
            )
            val body = payload.toRequestBody("application/json".toMediaType())

            val httpRequest = Request.Builder()
                .url("$baseUrl/mobile/venues/$venueId/orders")
                .header("Authorization", "Bearer $token")
                .header(com.avoqado.pos.core.data.network.RendirseRapido.LLAVE, externalId) // D9: «Reintentar» de esta venta sí sale
                .apply { permisoDeGerente?.let { header(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER, it) } }
                .post(body)
                .build()

            val respuesta = withContext(Dispatchers.IO) {
                moneyClient.newCall(httpRequest).execute().use { response ->
                    RespuestaDeCrear(
                        response.code, response.body?.string() ?: "", response.header("Content-Type"),
                        response.header("ngrok-error-code"), response.header("X-Correlation-ID"),
                    )
                }
            }
            val responseCode = respuesta.code
            val responseBody = respuesta.body

            if (responseCode in 200..299) {
                val orderResponse = parseCreateOrderResponse(responseBody)
                // D14 (Codex r1 #2): el SERVIDOR devuelve la orden de esta llave aunque esté cancelada (respuesta perdida y un gerente la
                // canceló en el panel, o el combo que falló y no soltó su llave). Esa orden no se cobra: es un «no» sobre la llave, así
                // que el siguiente «Reintentar» estrena otra y crea la venta de nuevo. Una orden cancelada no tiene cobro que deduplicar.
                if (ordenYaCancelada(orderResponse.data?.status)) {
                    Log.w("📦", "⚠️ La llave ya era de una orden ${orderResponse.data?.status}: ${orderResponse.data?.id}")
                    return Result.failure(ServerException(409, VENTA_CANCELADA_CON_ESTA_LLAVE))
                }
                if (!CortesiaPersistida.confirmada(payload, responseBody)) {
                    // D14: la orden SÍ se creó (201) y no está cancelada; no es un «no» de la API. La llave se conserva: el reintento
                    // recibe la misma orden.
                    return Result.failure(ServerException(409, CortesiaPersistida.AVISO, rechazoDeLaApi = false))
                }
                Log.d("📦", "✅ Order created: ${orderResponse.data?.id}")
                // D12: la abrió esta caja (con la sucursal de la PETICIÓN); la marca va antes de que nadie la cobre.
                orderResponse.data?.id?.takeIf { it.isNotBlank() }?.let { cuentasAbiertasAqui?.marcar(venueId, it) }
                Result.success(orderResponse)
            } else {
                Log.e("📦", "❌ Order creation failed: $responseCode - $responseBody")
                val message = extractErrorMessage(responseBody) ?: "Error al crear orden ($responseCode)"
                Result.failure(
                    ServerException(
                        responseCode, message, leerCambiosDePrecio(responseBody), requerido = permisoRequerido(responseCode, responseBody),
                        rechazoDeLaApi = esRechazoDeLaApi(responseCode, respuesta.contentType, respuesta.ngrokError, respuesta.correlationId, responseBody),
                        totalCambiado = if (responseCode == 409) leerTotalCambiado(responseBody) else null,
                        // Fase 2 (hz:ca384958:D3): `STAMP_COMBO_CASH_SHORT`, `STAMP_COMBO_ONE_PAYMENT`…
                        codigo = codigoDelRechazo(responseBody),
                    ),
                )
            }
        } catch (e: Exception) {
            Log.e("📦", "❌ Order creation error: ${e.message}")
            Result.failure(e)
        }
    }

    private fun parseCreateOrderResponse(responseBody: String): CreateOrderResponse {
        // Backend can return either {"data": {...}} or {"order": {...}}.
        val decoded = json.decodeFromString<CreateOrderResponse>(responseBody)
        if (decoded.data != null) return decoded

        return try {
            val root = json.parseToJsonElement(responseBody).jsonObject
            val orderElement = root["order"] ?: root["data"]
            if (orderElement != null) {
                val orderData = json.decodeFromJsonElement(OrderData.serializer(), orderElement)
                decoded.copy(data = orderData)
            } else {
                decoded
            }
        } catch (_: Exception) {
            decoded
        }
    }

    /**
     * DELETE /mobile/venues/:venueId/orders/:orderId — con RESULTADO TIPADO.
     *
     * 🔴 Antes devolvía `Result<Unit>` con un `Exception("Error al cancelar orden")` para TODO lo
     * que no fuera 2xx: el 409 `ORDER_CANCEL_BLOCKED_BY_TERMINAL_CHARGE` —que dice QUÉ cobro
     * bloquea— se leía igual que una cuenta ya pagada o que un túnel caído, y el cuerpo ni se
     * cerraba. La cancelación durable necesita distinguirlos: sólo uno de ellos significa «vuelve
     * a esperar el desenlace del cobro».
     *
     * @param venueId el venue de la ORDEN. Una cancelación pendiente sobrevive a un cambio de
     *   sucursal, así que no puede apuntar al venue activo.
     */
    suspend fun cancelOrder(
        orderId: String,
        venueId: String? = null,
        reason: String? = null,
    ): ResultadoDeCancelarOrden {
        val venue = venueId ?: secureStorage.venueId ?: return ResultadoDeCancelarOrden.SinRed
        val token = secureStorage.accessToken ?: return ResultadoDeCancelarOrden.SinRed

        return try {
            val cuerpo = buildJsonObject {
                reason?.takeIf { it.isNotBlank() }?.let { put("reason", JsonPrimitive(it)) }
            }.toString().toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("$baseUrl/mobile/venues/$venue/orders/$orderId")
                .header("Authorization", "Bearer $token")
                // Esta cancelación presenta su propio error con contexto (la hoja de pendientes):
                // un 403 aquí no puede sacar el modal global encima de la pantalla del cajero.
                .header(ForbiddenInterceptor.LOCAL_ERROR_HEADER, "1")
                .conQuienLaHizo()
                .delete(cuerpo)
                .build()

            // `moneyClient`: plazos cortos y FAIL_FAST — una llamada de la ruta del dinero no se
            // queda esperando a que una persona teclee un PIN. El cuerpo se lee y se CIERRA.
            val respuesta = withContext(Dispatchers.IO) {
                moneyClient.newCall(request).execute().use { response ->
                    RespuestaCruda(
                        code = response.code,
                        contentType = response.header("Content-Type"),
                        ngrokError = response.header("ngrok-error-code"),
                        body = response.body?.string() ?: "",
                    )
                }
            }
            leerCancelacionDeOrden(respuesta.code, respuesta.contentType, respuesta.ngrokError, respuesta.body)
                .also { Log.d("📦", "Cancelación de $orderId → ${respuesta.code} ⇒ $it") }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w("📦", "No se pudo cancelar la orden $orderId: ${e.message}")
            ResultadoDeCancelarOrden.SinRed
        }
    }

    /**
     * Lo que contestó el servidor, tal cual (cancelar una orden, crear una de «Pagar después»). [correlationId] es el `X-Correlation-ID`
     * que el SERVIDOR pone en cada respuesta (hz:77672fb6:D3): sin él, un 4xx no lo contestó nuestra API ([esRechazoDeLaApi]).
     */
    data class RespuestaCruda(
        val code: Int,
        val contentType: String?,
        val ngrokError: String?,
        val body: String,
        val correlationId: String? = null,
    )


    /**
     * Guarda en la captura lo que contestó el 2xx. 🔴 D2 v7: sólo lo que falle DESPUÉS de comprobar el cobro (`aplicado`) sube como
     * excepción genérica (y quien llama la vuelve [CobroRegistradoSinGuardar]). Lo que no se pudo comprobar —sin poder leer la
     * captura, o un cuerpo que no confirma— lanza [ResultadoNoComprobado], también si además falla su escritura (doble fallo): un
     * 2xx sin comprobar nunca se pinta «cobrado».
     */
    private suspend fun guardarRespuestaDeCaptura(
        venueId: String,
        key: String,
        channel: CanalDelCobro,
        body: String,
        /** Lo que entró al cajón si el cobro queda comprobado ([importeCobradoEnEfectivo]). */
        importeCobradoCents: Int,
        importeAceptadoCents: Int? = null,
    ) {
        val dao = capturedPayments ?: return
        val result = try {
            val original = dao.findForVenue(venueId, key) ?: return // Unsupported/no-reservation flows keep their existing contract.
            if (original.syncStatus == "SYNCED") return
            // Se compara contra lo que el cajero aceptó; lo que se guarda sigue siendo la captura original (evidencia Q15). 🔴 Codex POS
            // r3 #1: sin importe aceptado, contra la FILA FINAL (su importe y su ajuste, `actualizarApartado`), como la cola y la consulta
            // por llave: el SERVIDOR pudo corregir el total sin `priceChanges` (un combo) y mezclar la captura con el ajuste final mentía.
            ConciliacionDelCobro.evaluar(original.q15CaptureJson, venueId, key, channel, body, redondeoFirmadoCents = original.cashRoundingCents,
                importeFinalCents = importeAceptadoCents ?: original.amountCents)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Ronda final (A4, regla única): sin leer la fila o la captura, o sin poder evaluar, no se comprobó nada.
            Log.e("💵", "⚠️ No se pudo leer o evaluar la captura de $key tras el 2xx: ${e.message}")
            noComprobado(dao, venueId, key, e)
        }
        val ahora = System.currentTimeMillis()
        if (!result.aplicado) {
            // Como hoy (Q15/H2, 11-oct): queda por revisar. Si su escritura falla, se dice en el log; sigue siendo «no comprobado».
            val fallo = try {
                check(dao.registrarResultadoQ15(venueId, key, false, result.motivo, result.resultadoJson, ahora) == 1)
                null
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("💵", "⚠️ 2xx sin comprobar y sin poder guardar su resultado ($key): ${e.message}")
                e
            }
            noComprobado(dao, venueId, key, fallo, result.motivo ?: ConciliacionDelCobro.RESULTADO_NO_COMPROBADO)
        }
        // 🔴 Rediseño r9: con la reserva todavía `EN_VUELO`, el cobro queda SYNCED y su venta entra al cajón en la MISMA escritura,
        // con el importe definitivo. Si la cola o «Sí se cobró» ya la habían sacado, ya está anotada: no se anota otra vez.
        val escribir: suspend () -> Boolean = { dao.registrarResultadoQ15(venueId, key, true, result.motivo, result.resultadoJson, ahora) == 1 }
        check(salida?.salir(key, conDosXx = true, delFlujo = true, importe = { importeCobradoCents }, transicion = escribir) ?: escribir())
        // D22: el cobro quedó SYNCED: Ventas e Informes de esta sucursal se recargan solos si se están viendo.
        avisosDeVentas.subio(venueId)
    }

    /**
     * 🔴 Ronda final (A4, regla única de las dos apps): todo 2xx que NO comprobó el cobro —`aplicado == false`, o no se pudo leer
     * la fila o la captura, o evaluarla— es el error de hoy ([ResultadoNoComprobado]) MÁS la retención de respaldo
     * «resultado no comprobado», como mejor esfuerzo (con log si falla). Con la marca, «Cancelar» sólo la suelta y la cola no la
     * da por cobrada. [CobroRegistradoSinGuardar] queda sólo para el 2xx que `evaluar` sí dio por aplicado.
     */
    private suspend fun noComprobado(
        dao: com.avoqado.pos.core.data.local.database.PendingPaymentDao,
        venueId: String,
        key: String,
        causa: Throwable?,
        motivo: String = ConciliacionDelCobro.RESULTADO_NO_COMPROBADO,
    ): Nothing {
        try {
            dao.retenerPagoQ15(venueId, key, motivo, System.currentTimeMillis())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("💵", "⚠️ No se pudo marcar por revisar el 2xx sin comprobar ($key); sigue EN_VUELO: ${e.message}")
        }
        throw ResultadoNoComprobado(causa)
    }

    // MARK: - Fast Cash Payment (no products)

    suspend fun recordFastCashPayment(
        amount: Int,
        staffId: String,
        tip: Int = 0,
        splitType: String = "FULLPAYMENT",
        idempotencyKey: String = java.util.UUID.randomUUID().toString(),
        /**
         * Cobro registrado a mano (tarjeta de una terminal ajena,
         * transferencia). null = efectivo, que es como se comportaba antes.
         * ADITIVO: el server usa CASH cuando no llega.
         */
        manualMethod: com.avoqado.pos.payment.domain.ManualPaymentMethod? = null,
        /**
         * Tipo de pago del catálogo. EXCLUYENTE con `manualMethod`: el server rechaza
         * `method` + `tenderTypeId` juntos a propósito (ambigüedad de dinero) y resuelve
         * él la comisión/cajón/forma SAT desde su historial.
         */
        tenderType: com.avoqado.pos.payment.domain.TenderTypeOption? = null,
        /**
         * 🔴 EL CLIENTE DE LA VENTA. El cajero puede elegirlo en el carrito y hasta hoy
         * el cobro rápido lo TIRABA: la orden `FAST-*` nacía anónima aunque la pantalla
         * dijera lo contrario — sin historial, sin CFDI y sin atribución.
         *
         * ADITIVO y opcional. El server valida contra ESTE negocio y, si el id no sirve,
         * registra la venta anónima y AVISA (`customerLink`): un cliente inválido jamás
         * rechaza dinero ya cobrado.
         */
        customerId: String? = null,
        capturedVenueId: String? = null,
        /** Redondeo de efectivo: el ajuste de caja y su modo, decididos por el POS (0/null = sin). */
        cashRoundingCents: Int = 0,
        cashRoundingMode: String? = null,
        /** Varias cajas: la caja del aparato al empezar el cobro (`cajaDelCobro`). null = no viaja. */
        cajaDelCobro: String? = null,
        /** vc-r7 #2: la gaveta capturada al tocar, ya con el id del servidor; el SERVIDOR no la cambia por la abierta al recibirlo. */
        cashDrawerSessionId: String? = null,
        /** hz:e37ffebf:D4: las estrellas que dio el cliente. null = no viaja. */
        rating: Int? = null,
        /** hz:f0195707:D2: el código de quien recomendó ([CreateOrderRequest.referralCode]). null = no viaja. */
        referralCode: String? = null,
        /** hz:15ec4b14:D11: ver [campoDeLaTarjetaPorConfirmar]. */
        tarjetaPorConfirmar: String? = null,
    ): Result<CashPayResult> {
        if (capturedVenueId != null && capturedVenueId.isBlank()) return Result.failure(Exception("No venue"))
        val venueId = capturedVenueId ?: secureStorage.venueId ?: return Result.failure(Exception("No venue"))
        if (staffId.isBlank()) return Result.failure(Exception("No staff"))

        return try {
            val bodyJson = buildFastPaymentPayload(
                venueId = venueId,
                amount = amount,
                tip = tip,
                splitType = splitType,
                staffId = staffId,
                idempotencyKey = idempotencyKey,
                manualMethod = manualMethod,
                tenderType = tenderType,
                customerId = customerId,
                cashRoundingCents = cashRoundingCents,
                cashRoundingMode = cashRoundingMode,
                cajaDelCobro = cajaDelCobro,
                cashDrawerSessionId = cashDrawerSessionId,
                rating = rating,
                referralCode = referralCode,
                tarjetaPorConfirmar = tarjetaPorConfirmar,
            )

            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/venues/$venueId/fast")
                .post(bodyJson.toRequestBody("application/json".toMediaType()))
                .build()

            val (code, body) = withContext(Dispatchers.IO) {
                val response = moneyClient.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

            if (code in 200..299) {
                try {
                    avisarSiNoSeRegistroElRedondeo(cashRoundingCents, body, idempotencyKey)
                    guardarRespuestaDeCaptura(venueId, idempotencyKey, CanalDelCobro.FAST, body,
                        importeCobradoCents = extractCashRetainedCentsFromResponse(body) ?: (amount + tip + cashRoundingCents))
                    Log.d("💵", "✅ Fast cash payment recorded: $amount cents, body: ${body.take(200)}")
                    val paymentId = extractPaymentIdFromResponse(body)
                    val accessKey = extractReceiptAccessKeyFromResponse(body)
                    val receiptUrl = extractReceiptUrlFromResponse(body)
                    val inventoryWarning = extractInventoryWarningMessageFromResponse(body)
                    val customerWarning = extractCustomerLinkWarningFromResponse(body)
                    Log.d("💵", "Extracted paymentId: $paymentId, receiptAccessKey: $accessKey, receiptUrl: $receiptUrl, inventoryWarning: ${inventoryWarning != null}, customerWarning: ${customerWarning != null}")
                    Result.success(
                        CashPayResult(
                            paymentId = paymentId,
                            receiptAccessKey = accessKey,
                            receiptUrl = receiptUrl,
                            inventoryWarningMessage = inventoryWarning,
                            customerLinkWarning = customerWarning,
                        ),
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: ResultadoNoComprobado) {
                    // Como hoy: el 2xx no confirma el cobro. La causa no se calla (ronda 1, M2).
                    Log.e("💵", "⚠️ 2xx sin comprobar ($idempotencyKey): ${e.cause?.message ?: "el cuerpo no confirma el cobro"}")
                    Result.failure(e)
                } catch (e: Exception) {
                    // 2xx: el servidor ya lo tiene. Lo que falló es de este aparato (D2 v7, punto 7).
                    Log.e("💵", "⚠️ Fast cash payment registrado (2xx) pero no se pudo guardar aquí: ${e.message}")
                    Result.failure(CobroRegistradoSinGuardar(e, extractCashRetainedCentsFromResponse(body) ?: (amount + tip + cashRoundingCents)))
                }
            } else {
                Log.e("💵", "❌ Fast cash payment failed ($code): $body")
                // hz:f32fb920:D9: el «(403)» no le dice nada a la cajera; la ventana global ya dijo el motivo y aquí va el resumen en llano.
                val texto = when {
                    code == 403 && com.avoqado.pos.core.data.network.RespuestaProhibida.esVentasApagadas(body) ->
                        com.avoqado.pos.core.data.network.ErrorNotifier.VENTAS_APAGADAS
                    code == 403 -> COBRO_RECHAZADO_SIN_PERMISO
                    // El motivo del servidor, como en el cobro de una cuenta (hz:nube0000:na6aaa61): salía sólo «(400)».
                    code in 400..499 -> mensajeDelRechazo(code, body)
                    else -> "Error al registrar pago rápido ($code)"
                }
                Result.failure(ServerException(code, texto))
            }
        } catch (e: Exception) {
            Log.e("💵", "❌ Fast cash payment error: ${e.message}")
            Result.failure(e)
        }
    }

    // MARK: - Record Cash Payment

    /**
     * paymentId + recibo digital (para el QR en efectivo).
     *
     * `receiptUrl` es la que arma el backend y apunta al dashboard (calificación + autofactura);
     * `receiptAccessKey` queda de respaldo para armarla si la respuesta no la trae.
     */
    data class CashPayResult(
        val paymentId: String?,
        val receiptAccessKey: String?,
        val receiptUrl: String? = null,
        /**
         * Mensaje del aviso de inventario post-cobro (payment.inventoryWarning.message).
         * El cobro SIEMPRE quedó registrado; esto avisa si el stock quedó en negativo
         * o no se pudo descontar. null = sin faltantes o versión vieja del server.
         */
        val inventoryWarningMessage: String? = null,
        /**
         * 🔴 DINERO. Saldo (centavos) que le queda a la ORDEN según el server.
         * Manda sobre la aritmética local del carrito en pago dividido — ver
         * [extractRemainingBalanceCentsFromResponse]. null = no vino.
         */
        val remainingBalanceCents: Int? = null,
        /**
         * 🔴 DINERO. `PENDING` · `PARTIAL` · `PAID` de la ORDEN tras este cobro.
         * Manda sobre [remainingBalanceCents] cuando dice PAID — ver
         * [extractOrderPaymentStatusFromResponse]. null = no vino.
         */
        val orderPaymentStatus: String? = null,
        /**
         * Aviso del server sobre EL CLIENTE de esta venta (`customerLink`): el id que
         * mandó el POS no existe en este negocio, la venta ya tenía otro cliente, o no
         * se pudo verificar. Español, listo para el toast ámbar.
         *
         * 🔴 El cobro SÍ quedó registrado en todos esos casos. Es un aviso, jamás un
         * error, y jamás un motivo para volver a cobrar: el cliente se reasigna con
         * `attachCustomerToPayment`. null = vinculado, venta anónima, o server viejo.
         */
        val customerLinkWarning: String? = null,
        /** Importe base que el server realmente registró, en centavos. */
        val recordedAmountCents: Int? = null,
        /** Propina que el server realmente registró, en centavos. */
        val recordedTipCents: Int? = null,
        /** Cambio que el server determinó tras releer la orden, en centavos. */
        val authoritativeChangeCents: Int? = null,
        /**
         * Lo que se queda en el cajón por este cobro, en centavos enteros (`payment.cashRetainedCents`, Task S2 del
         * SERVIDOR; hoy = importe + propina registrados, y Rappi 2b le sumará su PAY_IN). Con él, cambio = recibido −
         * esto. null = servidor viejo: el cambio se calcula como siempre. Contrato acordado con Rappi 2b (21-oct).
         */
        val cashRetainedCents: Int? = null,
        /** Redondeo de efectivo que el SERVIDOR registró (centavos con signo, `payment.cashRoundingCents`); null = no vino. */
        val cashRoundingCents: Int? = null,
        /** hz:14c40593:D4 (A10): el aviso de que el dinero entró a otra cuenta, donde están sus productos; el saldo de arriba no es suyo. */
        val enOtraCuenta: String? = null,
    )

    /**
     * hz:f32fb920:D1 (opción A del founder): el pago de vales en efectivo con esa llave, si el SERVIDOR lo tiene, leído como la respuesta
     * del `/pay` ([ResultadoDeEfectivoPorLlave.pagoDeVales]). null = no lo tiene TODAVÍA, no se pudo saber (sin red, 403, 5xx) o no es
     * nuestra API: nunca prueba que el pago no entró (un primer envío lento puede guardarse después, Codex r7 #2).
     */
    suspend fun pagoDeValesPorLlave(venueId: String, llave: String, orderId: String): CashPayResult? = try {
        val url = "${ApiConstants.BASE_URL}/mobile/venues/".toHttpUrl().newBuilder()
            .addPathSegment(venueId).addPathSegment("payments").addPathSegment("by-key").addPathSegment(llave).build()
        val request = Request.Builder().url(url).header(ForbiddenInterceptor.BACKGROUND_HEADER, "1").get().build()
        // Codex r8 #2, r9 y r10: la CAJERA espera esto en «Procesando pago…» sin «Cancelar». Tope de 5 s a la ESPERA: la llamada corre
        // en su propio hilo (`execute`, cuyo error se atrapa aquí; con `enqueue` OkHttp relanza un error que no es de red en su hilo y
        // tumba la app) y se corta aunque el autenticador esté renovando la sesión o el DNS siga colgado. Sin respuesta = null.
        val call = client.newCall(request)
        val resultado = kotlinx.coroutines.CompletableDeferred<String?>()
        Dispatchers.IO.asExecutor().execute {
            resultado.complete(runCatching { call.execute().use { if (it.isSuccessful) it.body?.string() else null } }.getOrNull())
        }
        // Al vencer o al cerrarse la pantalla (Codex r11), la llamada se cancela: no se queda ocupando un hilo.
        val body = try { kotlinx.coroutines.withTimeoutOrNull(5_000) { resultado.await() } } finally { if (!resultado.isCompleted) call.cancel() }
        body?.let { ResultadoDeEfectivoPorLlave.pagoDeVales(it, venueId, llave, orderId) }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("OrderRepository", "No se pudo consultar el pago por llave: ${e.message}")
        null
    }

    suspend fun recordCashPayment(
        orderId: String,
        amount: Int,
        staffId: String,
        tip: Int = 0,
        splitType: String = "FULLPAYMENT",
        idempotencyKey: String = java.util.UUID.randomUUID().toString(),
        /**
         * Cobro registrado a mano (tarjeta de una terminal ajena,
         * transferencia). null = efectivo, que es como se comportaba antes.
         * ADITIVO: el server usa CASH cuando no llega.
         */
        manualMethod: com.avoqado.pos.payment.domain.ManualPaymentMethod? = null,
        /**
         * Tipo de pago del catálogo. EXCLUYENTE con `manualMethod`: el server rechaza
         * `method` + `tenderTypeId` juntos a propósito (ambigüedad de dinero) y resuelve
         * él la comisión/cajón/forma SAT desde su historial.
         */
        tenderType: com.avoqado.pos.payment.domain.TenderTypeOption? = null,
        capturedVenueId: String? = null,
        /**
         * El importe que el cajero ya aceptó en pantalla porque el servidor cambió el precio EN LÍNEA (precio que vio el
         * cliente). Sólo cambia contra qué se compara el resultado; la captura original no se toca. null = como siempre.
         */
        importeAceptadoCents: Int? = null,
        /** Rappi 2b: efectivo ya recibido con un saldo guardado ⇒ viaja con `isOfflineReplay` (el contrato del replay). */
        capturaPrevia: Boolean = false,
        /**
         * D1 «fotocopia del ticket»: la copia de los renglones del papel de ESTA parte, ya serializada por `CopiaDelTicket` (JSON
         * válido y dentro de los topes). Viaja tal cual como `lineasDelTicket`. null = no viaja y el body queda byte a byte como hoy.
         */
        lineasDelTicket: String? = null,
        /**
         * D12 (Codex r1 #4): la caja de la venta, YA con el id del servidor (`CashDrawerRepository.idDeCajaParaElServidor`). vc-r7 #2:
         * viaja también en línea (sin [capturaPrevia]): es la gaveta capturada al tocar, y el SERVIDOR no la cambia por la que esté
         * abierta al recibir el cobro. null = no viaja.
         */
        cashDrawerSessionId: String? = null,
        /** Redondeo de efectivo: el ajuste de caja y su modo, decididos por el POS (0/null = sin; el cuerpo queda como hoy). */
        cashRoundingCents: Int = 0,
        cashRoundingMode: String? = null,
        /**
         * hz:52819893:D3: lo que faltaba de la cuenta (centavos, sin propina) cuando la caja la leyó para armar ESTE cobro (pago mixto
         * de Mesas). Si otra caja abonó en medio y el importe ya no cabe, el SERVIDOR no lo recorta: contesta 409
         * `ORDER_BALANCE_CHANGED` sin registrar nada. Nunca con [capturaPrevia] (lo ya recibido no se rechaza). null = no viaja.
         */
        expectedRemainingCents: Int? = null,
        /** Varias cajas: la caja del aparato al empezar el cobro (`cajaDelCobro`). null = no viaja. */
        cajaDelCobro: String? = null,
        /** hz:e37ffebf:D4: las estrellas que dio el cliente. null = no viaja. */
        rating: Int? = null,
        /** hz:15ec4b14:D11: ver [campoDeLaTarjetaPorConfirmar]. */
        tarjetaPorConfirmar: String? = null,
    ): Result<CashPayResult> {
        if (capturedVenueId != null && capturedVenueId.isBlank()) return Result.failure(Exception("No venue"))
        val venueId = capturedVenueId ?: secureStorage.venueId ?: return Result.failure(Exception("No venue"))
        if (staffId.isBlank()) return Result.failure(Exception("No staff"))

        return try {
            val bodyJson = buildString {
                append("{")
                append("\"venueId\":\"$venueId\",")
                append("\"amount\":$amount,")
                append("\"tip\":$tip,")
                append("\"status\":\"COMPLETED\",")
                // Con un tipo del catálogo viaja la REFERENCIA {id, revision} y NO
                // `method`: el server los rechaza juntos y resuelve él la semántica.
                if (tenderType != null) {
                    append("\"tenderTypeId\":\"${tenderType.id}\",")
                    append("\"tenderRevision\":${tenderType.revision},")
                } else {
                    append("\"method\":\"${manualMethod?.serverMethod ?: "CASH"}\",")
                    manualMethod?.externalSource?.let { append("\"externalSource\":\"$it\",") }
                }
                append("\"splitType\":\"$splitType\",")
                append("\"staffId\":\"$staffId\",")
                append("\"source\":\"AVOQADO_ANDROID\",")
                if (capturaPrevia) append("\"isOfflineReplay\":true,")
                // Un id inválido para el servidor no viaja (sería un 400 permanente), como `PaymentSyncService.cajaDelCobroParaElServidor`.
                cashDrawerSessionId?.takeIf { it.isNotBlank() && it.length <= 64 }
                    ?.let { append("\"cashDrawerSessionId\":${JsonPrimitive(it)},") }
                // Un OBJETO JSON (sus textos ya vienen escapados): se pega como valor. Se vuelve a leer antes, porque un texto roto
                // dejaría el body inválido y el cobro rebotaría por una copia que es sólo texto del ticket: sin objeto, no viaja.
                lineasDelTicket?.let { runCatching { Json.parseToJsonElement(it) as JsonObject }.getOrNull() }
                    ?.let { append("\"lineasDelTicket\":$it,") }
                expectedRemainingCents?.takeIf { !capturaPrevia && it >= 0 }?.let { append("\"expectedRemainingCents\":$it,") }
                append("\"idempotencyKey\":\"$idempotencyKey\"")
                append(camposDeRedondeo(cashRoundingCents, cashRoundingMode))
                append(campoDeLaCaja(cajaDelCobro))
                append(campoDeLaCalificacion(rating))
                append(campoDeLaTarjetaPorConfirmar(tarjetaPorConfirmar))
                append("}")
            }

            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/venues/$venueId/orders/$orderId/pay")
                .header(com.avoqado.pos.core.data.network.RendirseRapido.LLAVE, idempotencyKey) // D9: «Reintentar» de esta venta sí sale
                .post(bodyJson.toRequestBody("application/json".toMediaType()))
                .build()

            val (code, body) = withContext(Dispatchers.IO) {
                val response = moneyClient.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

            if (code in 200..299) {
                // Codex r14 A5: lo que el servidor registró, una sola vez: lo usan la captura y, si lo local falla, el respaldo.
                val cashRetained = extractCashRetainedCentsFromResponse(body)
                val importeCobrado = importeCobradoEnEfectivo(
                    extractRecordedAmountCentsFromResponse(body), extractRecordedTipCentsFromResponse(body), amount + tip + cashRoundingCents,
                    cashRetainedCents = cashRetained,
                )
                avisarSiNoSeRegistroElRedondeo(cashRoundingCents, body, idempotencyKey)
                try {
                    guardarRespuestaDeCaptura(
                        venueId, idempotencyKey, CanalDelCobro.ORDER, body,
                        importeCobradoCents = importeCobrado,
                        importeAceptadoCents = importeAceptadoCents,
                    )
                    Log.d("💵", "✅ Cash payment recorded for order: $orderId")
                    val paymentId = extractPaymentIdFromResponse(body)
                    val accessKey = extractReceiptAccessKeyFromResponse(body)
                    val receiptUrl = extractReceiptUrlFromResponse(body)
                    val inventoryWarning = extractInventoryWarningMessageFromResponse(body)
                    val enOtraCuenta = com.avoqado.pos.tables.domain.cobroEnOtraCuenta(body)
                    val remainingBalance = if (enOtraCuenta == null) extractRemainingBalanceCentsFromResponse(body) else null
                    val orderPaymentStatus = if (enOtraCuenta == null) extractOrderPaymentStatusFromResponse(body) else null
                    val recordedAmount = extractRecordedAmountCentsFromResponse(body)
                    val recordedTip = extractRecordedTipCentsFromResponse(body)
                    val authoritativeChange = extractChangeCentsFromResponse(body)
                    Log.d("💵", "   paymentId: $paymentId, receiptAccessKey: $accessKey, receiptUrl: $receiptUrl, inventoryWarning: ${inventoryWarning != null}, remainingBalance: $remainingBalance, orderPaymentStatus: $orderPaymentStatus, recordedAmount: $recordedAmount, recordedTip: $recordedTip, change: $authoritativeChange, cashRetained: $cashRetained")
                    Result.success(
                        CashPayResult(
                            paymentId = paymentId,
                            receiptAccessKey = accessKey,
                            receiptUrl = receiptUrl,
                            inventoryWarningMessage = inventoryWarning,
                            remainingBalanceCents = remainingBalance,
                            orderPaymentStatus = orderPaymentStatus,
                            recordedAmountCents = recordedAmount,
                            recordedTipCents = recordedTip,
                            authoritativeChangeCents = authoritativeChange,
                            cashRetainedCents = cashRetained,
                            cashRoundingCents = extractCashRoundingCentsFromResponse(body),
                            enOtraCuenta = enOtraCuenta,
                        ),
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: ResultadoNoComprobado) {
                    // Como hoy: el 2xx no confirma el cobro. La causa no se calla (ronda 1, M2).
                    Log.e("💵", "⚠️ 2xx sin comprobar ($idempotencyKey): ${e.cause?.message ?: "el cuerpo no confirma el cobro"}")
                    Result.failure(e)
                } catch (e: Exception) {
                    // 2xx: el servidor ya lo tiene. Lo que falló es de este aparato (D2 v7, punto 7).
                    Log.e("💵", "⚠️ Cash payment registrado (2xx) pero no se pudo guardar aquí: ${e.message}")
                    Result.failure(CobroRegistradoSinGuardar(e, importeCobrado))
                }
            } else {
                Log.e("💵", "❌ Cash payment failed ($code): $body")
                Result.failure(ServerException(code, mensajeDelRechazo(code, body), codigo = codigoDelRechazo(body)))
            }
        } catch (e: Exception) {
            Log.e("💵", "❌ Cash payment error: ${e.message}")
            Result.failure(e)
        }
    }

    // MARK: - Attach customer to completed payment

    /**
     * Liga al cliente con la venta ya cobrada. Sellos tardíos: el éxito trae el sello que el servidor sumó (o por qué no)
     * — campo `loyalty`, OPCIONAL: null con un servidor viejo o si no se puede leer, y la liga sigue siendo un éxito.
     */
    suspend fun attachCustomerToPayment(
        paymentId: String?,
        customerId: String,
    ): Result<SaleStampOutcome?> {
        val venueId = secureStorage.venueId ?: return Result.failure(Exception("No venue selected"))
        val token = secureStorage.accessToken ?: return Result.failure(Exception("Not authenticated"))
        val normalizedPaymentId = paymentId?.takeIf { it.isNotBlank() }
            ?: return Result.failure(Exception("No payment selected"))
        val normalizedCustomerId = customerId.takeIf { it.isNotBlank() }
            ?: return Result.failure(Exception("No customer selected"))

        return try {
            val bodyJson = buildJsonObject {
                put("customerId", normalizedCustomerId)
            }.toString()

            val request = Request.Builder()
                .url("$baseUrl/mobile/venues/$venueId/payments/$normalizedPaymentId/customer")
                .header("Authorization", "Bearer $token")
                .post(bodyJson.toRequestBody("application/json".toMediaType()))
                .build()

            val (code, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

            if (code in 200..299) {
                Log.d("👤", "✅ Customer attached to payment: $normalizedPaymentId")
                // Sellos tardíos: el servidor dice si esta liga sumó sello (campo `loyalty`, opcional).
                Result.success(leerSelloDeLaVenta(body, dentroDeLoyalty = true)?.also { recordarProgramaDeSellos(venueId, it) })
            } else {
                Log.e("👤", "❌ Attach customer failed ($code): $body")
                val message = extractErrorMessage(body) ?: "Error al agregar cliente ($code)"
                Result.failure(ServerException(code, message))
            }
        } catch (e: Exception) {
            Log.e("👤", "❌ Attach customer error: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun attachCustomerToLatestPayment(
        customerId: String,
        amountCents: Int,
        tipCents: Int,
        staffId: String,
    ): Result<SaleStampOutcome?> {
        val venueId = secureStorage.venueId ?: return Result.failure(Exception("No venue selected"))
        val token = secureStorage.accessToken ?: return Result.failure(Exception("Not authenticated"))
        val normalizedCustomerId = customerId.takeIf { it.isNotBlank() }
            ?: return Result.failure(Exception("No customer selected"))
        if (amountCents <= 0) return Result.failure(Exception("No payment amount"))

        return try {
            val bodyJson = buildJsonObject {
                put("customerId", normalizedCustomerId)
                put("amountCents", amountCents)
                put("tipCents", tipCents)
                if (staffId.isNotBlank()) put("staffId", staffId)
            }.toString()

            val request = Request.Builder()
                .url("$baseUrl/mobile/venues/$venueId/payments/customer")
                .header("Authorization", "Bearer $token")
                .post(bodyJson.toRequestBody("application/json".toMediaType()))
                .build()

            val (code, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

            if (code in 200..299) {
                Log.d("👤", "✅ Customer attached to latest payment")
                Result.success(leerSelloDeLaVenta(body, dentroDeLoyalty = true)?.also { recordarProgramaDeSellos(venueId, it) })
            } else {
                Log.e("👤", "❌ Attach customer to latest payment failed ($code): $body")
                val message = extractErrorMessage(body) ?: "Error al agregar cliente ($code)"
                Result.failure(ServerException(code, message))
            }
        } catch (e: Exception) {
            Log.e("👤", "❌ Attach customer to latest payment error: ${e.message}")
            Result.failure(e)
        }
    }

    // MARK: - Sello de la venta (sellos tardíos)

    /** Plazo corto: la consulta corre detrás de «Cobro exitoso» y no tiene por qué colgarse 30 s. */
    private val selloClient: OkHttpClient by lazy { client.newBuilder().callTimeout(8, TimeUnit.SECONDS).build() }

    /**
     * `GET /mobile/venues/:venueId/payments/:paymentId/loyalty`: qué pasó con el sello de una venta que se cobró CON
     * cliente desde el carrito. 🔴 Nunca lanza: sin red, 403 (rol sin `loyalty:read`) o 404 (servidor viejo) son null y la
     * pantalla de éxito no cambia. Va marcada como tarea de FONDO: un 403 no puede abrir el teclado del PIN encima del
     * recibo.
     */
    suspend fun consultarSelloDeLaVenta(paymentId: String): SaleStampOutcome? {
        val venueId = secureStorage.venueId ?: return null
        val token = secureStorage.accessToken ?: return null
        if (paymentId.isBlank()) return null
        return try {
            val request = Request.Builder()
                .url("$baseUrl/mobile/venues/$venueId/payments/$paymentId/loyalty")
                .header("Authorization", "Bearer $token")
                .header(ForbiddenInterceptor.BACKGROUND_HEADER, "1")
                .get()
                .build()
            val (code, body) = withContext(Dispatchers.IO) {
                selloClient.newCall(request).execute().use { response -> response.code to (response.body?.string() ?: "") }
            }
            if (code !in 200..299) {
                Log.w("🎟️", "Sello de la venta $paymentId: HTTP $code")
                return null
            }
            leerSelloDeLaVenta(body, dentroDeLoyalty = false)?.also { recordarProgramaDeSellos(venueId, it) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("🎟️", "Sello de la venta $paymentId sin respuesta: ${e.message}")
            null
        }
    }

    /** El plazo de [saldoClient]. Seam de pruebas: se cambia antes de la primera consulta. */
    @androidx.annotation.VisibleForTesting
    internal var plazoTotalDelSaldoMs: Long = 2_000L

    /** D7: 2 s por consulta como máximo — corre entre «la tarjeta cobró» y «Cobro exitoso» (Codex fase 1 código r1 #2). */
    // Sin renovación de sesión (r2): un 401 aquí es «no se pudo confirmar», nunca una espera más larga por el candado y
    // el cliente de renovación. La consulta es informativa; la siguiente petición normal renueva la sesión como siempre.
    private val saldoClient: OkHttpClient by lazy {
        moneyClient.newBuilder().authenticator(okhttp3.Authenticator.NONE).callTimeout(plazoTotalDelSaldoMs, TimeUnit.MILLISECONDS).build()
    }

    private suspend fun esperarSinBloquear(call: okhttp3.Call): Pair<Int, String> =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancelarPorAbandono(it) }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (cont.isActive) cont.resumeWith(Result.failure(e))
                }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val leido = runCatching { response.use { it.code to (it.body?.string() ?: "") } }
                    if (cont.isActive) cont.resumeWith(leido)
                }
            })
        }

    /** Lo que la orden debe según el SERVIDOR (`preBillBalance`) y su estado de pago, de la MISMA respuesta. */
    data class SaldoDeLaOrden(
        val remainingCents: Int,
        val paymentStatus: String?,
        /** Fase 2 (hz:ca384958:D3): el estado de la orden (`CANCELLED`…), para `stampReward.cobrable = false`. */
        val status: String? = null,
    )

    /**
     * D7 (dividir por producto, fase 1, 27-oct): tras cobrar con TARJETA una parte de una venta partida, la terminal no dice
     * cuánto queda; se le pregunta al SERVIDOR (`GET .../orders/:id`, el mismo que lee Pedidos en línea). 🔴 Nunca lanza:
     * sin red, sin sesión o con una respuesta rara es null y quien llama lo DICE (nunca lo convierte en saldo cero).
     */
    suspend fun saldoDeLaOrden(orderId: String): SaldoDeLaOrden? {
        val venueId = secureStorage.venueId ?: return null
        val token = secureStorage.accessToken ?: return null
        if (orderId.isBlank()) return null
        return try {
            val request = Request.Builder()
                .url("$baseUrl/mobile/venues/$venueId/orders/$orderId")
                .header("Authorization", "Bearer $token")
                .header(ForbiddenInterceptor.BACKGROUND_HEADER, "1")
                .conPagadosAlLlegar()
                .get()
                .build()
            // Asíncrona y cancelable (Codex fase 1 r3): al vencerse el presupuesto del cobro se suelta YA, aunque el DNS del
            // sistema siga bloqueado; la llamada se cancela y su hilo termina por su cuenta.
            val (code, body) = esperarSinBloquear(saldoClient.newCall(request))
            if (code !in 200..299) return null
            val order = Json.parseToJsonElement(body).jsonObject["order"]?.jsonObject ?: return null
            val saldo = order["preBillBalance"]?.jsonObject?.get("remainingBalanceCents")?.jsonPrimitive?.contentOrNull
                ?.toDoubleOrNull()?.let { Math.round(it).toInt() } ?: return null
            SaldoDeLaOrden(
                remainingCents = saldo,
                paymentStatus = order["paymentStatus"]?.jsonPrimitive?.contentOrNull?.uppercase(),
                status = order["status"]?.jsonPrimitive?.contentOrNull?.uppercase(),
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("💵", "Saldo de la orden $orderId sin respuesta: ${e.message}")
            null
        }
    }

    /**
     * hz:62375354:D2 (Codex plan r1 #1 y #2): la revisión de la cita no puede estorbarle al cobro que viene detrás. Si falla, no
     * declara caído al SERVIDOR (apagaría la tarjeta de regalo) ni intenta renovar la sesión (su falla la heredaría el cobro 10 s).
     */
    private val revisionClient: OkHttpClient by lazy {
        client.newBuilder().authenticator(okhttp3.Authenticator.NONE)
            .apply { interceptors().removeAll { it is com.avoqado.pos.core.data.network.ConnectivityInterceptor } }
            .build()
    }

    /** El «no» del SERVIDOR a cobrar una cita: su texto y su código (el mismo con que rechazaría la venta). */
    data class RechazoDeLaCita(val motivo: String, val codigo: String? = null)

    /**
     * hz:62375354:D2: ¿por qué NO se puede cobrar la cita [reservationId]? Se pregunta al abrir el cobro, antes de recibir el dinero:
     * ya tiene su cuenta (abierta, pagada o junta con otra) o trae un anticipo en línea sin aplicar. Trae el texto del SERVIDOR.
     *
     * 🔴 Es sólo un aviso temprano: quien decide es crear la venta. Nunca lanza, y todo lo que no sea un «no» claro es null («sigue
     * como siempre»): sin red, SERVIDOR viejo (404), sin permiso, error o respuesta rara. A los [esperaMs] se cancela.
     */
    suspend fun motivoParaNoCobrarLaCita(
        reservationId: String,
        esperaMs: Long = ESPERA_DE_LA_REVISION_MS,
        /** hz:539f3754:D1: con cuántas personas se armó el carrito y cuántos lugares trae hoy; null = no se revisan las personas. */
        personasYLugares: Pair<Int, Int>? = null,
    ): RechazoDeLaCita? {
        val venueId = secureStorage.venueId ?: return null
        val token = secureStorage.accessToken ?: return null
        return try {
            val request = Request.Builder()
                .url(
                    "$baseUrl/mobile/venues/$venueId/orders/reservation-check/$reservationId" +
                        (personasYLugares?.let { (p, l) -> "?personas=$p&lugares=$l" } ?: ""),
                )
                .header("Authorization", "Bearer $token")
                .header(ForbiddenInterceptor.BACKGROUND_HEADER, "1")
                .get()
                .build()
            val (code, body) = kotlinx.coroutines.withTimeoutOrNull(esperaMs) { esperarSinBloquear(revisionClient.newCall(request)) } ?: return null
            if (code !in 200..299) return null
            val respuesta = Json.parseToJsonElement(body).jsonObject
            if (respuesta["chargeable"]?.jsonPrimitive?.contentOrNull != "false") return null
            respuesta["message"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?.let { RechazoDeLaCita(it, codigo = respuesta["code"]?.jsonPrimitive?.contentOrNull) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("💳", "Revisión de la cita sin respuesta: ${e.message}")
            null
        }
    }

    // MARK: - Send Receipt via Email

    /** [recipientCustomerId]: «al del cliente» cuando quien manda no ve su contacto (hz:e255fb63:D1); va en lugar de [email]. */
    suspend fun sendReceiptEmail(
        paymentId: String?,
        email: String?,
        receiptAccessKey: String? = null,
        recipientCustomerId: String? = null,
    ): Result<Unit> {
        val venueId = secureStorage.venueId ?: return Result.failure(Exception("No venue selected"))
        val token = secureStorage.accessToken ?: return Result.failure(Exception("Not authenticated"))
        val normalizedPaymentId = paymentId?.takeIf { it.isNotBlank() }
        val normalizedReceiptAccessKey = receiptAccessKey?.takeIf { it.isNotBlank() }

        if (normalizedPaymentId == null && normalizedReceiptAccessKey == null) {
            return Result.failure(Exception("No receipt identifier"))
        }

        return try {
            val bodyJson = buildJsonObject {
                email?.let { put("email", it) }
                recipientCustomerId?.let { put("recipientCustomerId", it) }
                normalizedPaymentId?.let { put("paymentId", it) }
                normalizedReceiptAccessKey?.let { put("receiptAccessKey", it) }
            }.toString()

            val request = Request.Builder()
                .url("$baseUrl/mobile/venues/$venueId/receipts/send-email")
                .header("Authorization", "Bearer $token")
                .post(bodyJson.toRequestBody("application/json".toMediaType()))
                .build()

            val (code, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

            if (code in 200..299) {
                Log.d("📧", "✅ Email receipt sent to $email")
                Result.success(Unit)
            } else {
                Log.e("📧", "❌ Email receipt failed ($code): $body")
                // «Al del cliente» falla por su ficha («Este cliente no tiene correo guardado.»): lo explica el SERVIDOR.
                if (recipientCustomerId != null && code in 400..499) {
                    Result.failure(Exception(ServerErrorText.fromResponseBody(body, "Error al enviar el ticket ($code)")))
                } else {
                    Result.failure(ServerException(code, "Error al enviar el ticket ($code)"))
                }
            }
        } catch (e: Exception) {
            Log.e("📧", "❌ Email receipt error: ${e.message}")
            Result.failure(e)
        }
    }

    // MARK: - Send Receipt via WhatsApp

    suspend fun sendReceiptWhatsApp(
        paymentId: String?,
        phone: String?,
        receiptAccessKey: String? = null,
        recipientCustomerId: String? = null,
    ): Result<Unit> {
        val venueId = secureStorage.venueId ?: return Result.failure(Exception("No venue"))
        val token = secureStorage.accessToken ?: return Result.failure(Exception("Not authenticated"))
        val normalizedPaymentId = paymentId?.takeIf { it.isNotBlank() }
        val normalizedReceiptAccessKey = receiptAccessKey?.takeIf { it.isNotBlank() }

        if (normalizedPaymentId == null && normalizedReceiptAccessKey == null) {
            return Result.failure(Exception("No receipt identifier"))
        }

        return try {
            val bodyJson = buildJsonObject {
                phone?.let { put("phone", it) }
                recipientCustomerId?.let { put("recipientCustomerId", it) }
                normalizedPaymentId?.let { put("paymentId", it) }
                normalizedReceiptAccessKey?.let { put("receiptAccessKey", it) }
            }.toString()

            val request = Request.Builder()
                .url("$baseUrl/mobile/venues/$venueId/receipts/send-whatsapp")
                .header("Authorization", "Bearer $token")
                .post(bodyJson.toRequestBody("application/json".toMediaType()))
                .build()

            val (code, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

            if (code in 200..299) {
                Log.d("📨", "✅ WhatsApp receipt sent to $phone")
                Result.success(Unit)
            } else {
                Log.e("📨", "❌ WhatsApp receipt failed ($code): $body")
                // «Al del cliente» falla por su ficha («Este cliente no tiene correo guardado.»): lo explica el SERVIDOR.
                if (recipientCustomerId != null && code in 400..499) {
                    Result.failure(Exception(ServerErrorText.fromResponseBody(body, "Error al enviar el ticket ($code)")))
                } else {
                    Result.failure(ServerException(code, "Error al enviar el ticket ($code)"))
                }
            }
        } catch (e: Exception) {
            Log.e("📨", "❌ WhatsApp receipt error: ${e.message}")
            Result.failure(e)
        }
    }
}

/**
 * Tarjeta de sellos fase 2 (hz:ca384958:D3): el efectivo de una venta con combo (`stampRewardCash`). El SERVIDOR canjea el combo y
 * mide en la misma transacción si [receivedCents] alcanza el total con la propina y el redondeo de [roundingMode] (`OFF` · `DOWN` ·
 * `NEAREST` · `UP`); si no, no crea la venta. 🔴 [roundingMode] es el modo del intento aunque su ajuste sea 0 (r12 #1).
 */
data class EfectivoDelCombo(val receivedCents: Int, val tipCents: Int, val roundingMode: String)
