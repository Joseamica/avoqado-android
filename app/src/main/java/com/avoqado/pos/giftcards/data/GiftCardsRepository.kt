package com.avoqado.pos.giftcards.data

import com.avoqado.pos.BuildConfig
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.cancelarPorAbandono
import com.avoqado.pos.core.data.network.conSello
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.logging.HttpLoggingInterceptor
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Singleton
class GiftCardsRepository @Inject constructor(private val client: OkHttpClient, private val secureStorage: SecureStorage) {
    private val tipoJson = "application/json; charset=utf-8".toMediaType()
    private val candadoDeAjustes = Any()
    private val turnosDeAjustes = mutableMapOf<String, Long>()
    private var venueObservado = secureStorage.venueId
    private fun cache(venue: String?): EstadoDeAjustes = venue?.let { secureStorage.leerAjustesDeTarjetas(it) }?.let {
        if (it == "null") EstadoDeAjustes.NoDisponible
        else runCatching { EstadoDeAjustes.Disponible(GiftCardsApi.parsearAjustes(it)) }.getOrNull()
    } ?: EstadoDeAjustes.Desconocido
    private val ajustes = MutableStateFlow(cache(venueObservado))
    val estadoDeAjustes = ajustes.asStateFlow()
    private val ajustesPorSucursal = MutableStateFlow<Map<String, EstadoDeAjustes>>(emptyMap())
    val cambiosDeAjustes = ajustesPorSucursal.asStateFlow()

    // Una respuesta de otro negocio no autoriza ni esconde esta entrada.
    fun ajustesParaEntrada(venueId: String): AjustesDeTarjetas? {
        if (venueId != secureStorage.venueId) return null
        when (ajustesPorSucursal.value[venueId]) {
            EstadoDeAjustes.NoDisponible, EstadoDeAjustes.Desconocido, EstadoDeAjustes.SinPermiso -> return null
            else -> Unit
        }
        return (cache(venueId) as? EstadoDeAjustes.Disponible)?.ajustes?.takeIf { it.capacidades.isNotEmpty() }
    }

    private fun baseSinLogs() = client.newBuilder().apply {
        interceptors().removeAll { com.avoqado.pos.core.di.esRegistroDeRed(it) }
        networkInterceptors().removeAll { com.avoqado.pos.core.di.esRegistroDeRed(it) }
    }
    private val clienteDeCaja by lazy {
        baseSinLogs().connectTimeout(5, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS).build()
    }
    internal val clienteDeGerente by lazy {
        baseSinLogs().connectTimeout(5, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).callTimeout(0, TimeUnit.SECONDS).build()
    }
    suspend fun refrescarAjustes(venueId: String): EstadoDeAjustes {
        val turno = synchronized(candadoDeAjustes) {
            if (venueObservado != venueId) { venueObservado = venueId; ajustes.value = cache(venueId) }
            ((turnosDeAjustes[venueId] ?: 0L) + 1L).also { turnosDeAjustes[venueId] = it }
        }
        val result = pedir(venueId, null, listOf("gift-cards", "settings"), parsear = GiftCardsApi::parsearAjustes)
        return synchronized(candadoDeAjustes) {
            // B no invalida la caché de A; sólo un refresco más nuevo de A puede hacerlo.
            if (turnosDeAjustes[venueId] != turno) return@synchronized ajustesPorSucursal.value[venueId] ?: cache(venueId)
            val nuevo = when (result) {
                is Respuesta.Ok -> {
                    if (result.valor.capacidades.isEmpty()) {
                        secureStorage.guardarAjustesDeTarjetas(venueId, null)
                        EstadoDeAjustes.NoDisponible
                    } else {
                        secureStorage.guardarAjustesDeTarjetas(venueId, GiftCardsApi.json.encodeToString(AjustesDeTarjetas.serializer(), result.valor))
                        EstadoDeAjustes.Disponible(result.valor)
                    }
                }
                is Respuesta.Rechazo -> when {
                    result.fallo.http == 404 && result.fallo.code == null -> {
                        secureStorage.guardarAjustesDeTarjetas(venueId, null); EstadoDeAjustes.NoDisponible
                    }
                    result.fallo.http == 403 && result.fallo.code == null -> EstadoDeAjustes.SinPermiso
                    else -> null
                }
                Respuesta.SinRespuesta -> null
            }
            if (nuevo != null) ajustesPorSucursal.value = ajustesPorSucursal.value + (venueId to nuevo)
            if (venueObservado == venueId && nuevo != null) ajustes.value = nuevo
            ajustesPorSucursal.value[venueId] ?: cache(venueId)
        }
    }
    private fun turnoNuevoDeAjustes(venueId: String) = synchronized(candadoDeAjustes) {
        turnosDeAjustes[venueId] = (turnosDeAjustes[venueId] ?: 0L) + 1L
    }

    /**
     * Prender desde el POS. Toma turno al salir y al volver: un GET anterior, o uno que salió mientras tanto con la foto de antes,
     * no pisa lo prendido al llegar tarde. Reintentar es seguro: si ya estaban prendidas, el servidor no escribe y responde lo mismo.
     */
    suspend fun prender(venueId: String): Respuesta<AjustesDeTarjetas> {
        turnoNuevoDeAjustes(venueId)
        val result = pedir(venueId, buildJsonObject { put("aceptaTerminos", true) }.toString(), listOf("gift-cards", "settings", "turn-on"), parsear = GiftCardsApi::parsearAjustes)
        if (result is Respuesta.Ok) synchronized(candadoDeAjustes) {
            turnoNuevoDeAjustes(venueId)
            secureStorage.guardarAjustesDeTarjetas(venueId, GiftCardsApi.json.encodeToString(AjustesDeTarjetas.serializer(), result.valor))
            val nuevo = EstadoDeAjustes.Disponible(result.valor)
            ajustesPorSucursal.value = ajustesPorSucursal.value + (venueId to nuevo)
            if (venueObservado == venueId) ajustes.value = nuevo
        }
        return result
    }

    suspend fun vender(venueId: String, cuerpo: String, sello: Long? = null): Respuesta<VentaDeTarjetas> = pedir(venueId, cuerpo, listOf("gift-cards", "orders"), sello = sello, parsear = GiftCardsApi::parsearVenta)
    suspend fun consultar(venueId: String, prueba: PruebaDeTarjeta): Respuesta<ConsultaDeSaldo> = pedir(venueId, GiftCardsApi.cuerpoDeConsulta(prueba), listOf("gift-cards", "lookup"), parsear = GiftCardsApi::parsearConsulta)
    suspend fun cobrar(venueId: String, orderId: String, cuerpo: String): Respuesta<CobroConSaldo> = pedir(venueId, cuerpo, listOf("orders", orderId, "pay-gift-card"), parsear = GiftCardsApi::parsearCobro)
    suspend fun cobrarNuevaCuenta(venueId: String, cuerpo: String): Respuesta<CobroConSaldo> = pedir(venueId, cuerpo, listOf("gift-cards", "pay-new-order"), parsear = GiftCardsApi::parsearCobro)
    suspend fun recuperarCobro(venueId: String, llave: String): Respuesta<CobroConSaldo?> = pedir(venueId, null, listOf("gift-cards", "payments", llave), parsear = GiftCardsApi::parsearRecuperacion)
    /** 🔴 hz:a029cb6b:D26: pregunta por el cobro Y, si no existe, cierra su llave: después de un `Ok(null)` ya no se puede cobrar con ella. */
    suspend fun cerrarCobro(venueId: String, llave: String): Respuesta<CobroConSaldo?> = pedir(venueId, "{}", listOf("gift-cards", "payments", llave, "close"), parsear = GiftCardsApi::parsearCierre)
    /**
     * Permisos 4e-2 (hz:1c2e2347:D7): con el PIN del gerente van su token ([autorizacion]) y el tope que leyó ([hastaCentavos]), y la
     * petición sale sellada con la sesión que pidió el PIN ([sello]). Sin token, el cuerpo es el de siempre.
     */
    suspend fun regresarSaldoYCancelar(venueId: String, orderId: String, operationKey: String, autorizacion: String? = null,
        hastaCentavos: Long? = null, sello: Long? = null): Respuesta<Unit> = pedir(venueId, buildJsonObject {
        put("operationKey", operationKey)
        if (autorizacion != null) { put("autorizacion", autorizacion); put("hastaCentavos", hastaCentavos) }
    }.toString(), listOf("orders", orderId, "gift-balance-return-and-cancel"), sello = sello) { confirmar(it, "cancelled") }
    suspend fun cuenta(venueId: String, orderId: String): Respuesta<CuentaDeTarjetas> = pedir(venueId, null, listOf("gift-cards", "orders", orderId), parsear = GiftCardsApi::parsearCuenta)
    suspend fun reenviar(venueId: String, giftCardId: String, operationKey: String): Respuesta<ResultadoDeReenvio> = pedir(venueId, operacion(operationKey), listOf("gift-cards", giftCardId, "resend"), parsear = GiftCardsApi::parsearReenvio)
    suspend fun cambiarDestino(venueId: String, giftCardId: String, operationKey: String, canal: String, telefonoE164: String?, correo: String?): Respuesta<ResultadoDeReenvio> = pedir(venueId, buildJsonObject {
        put("operationKey", operationKey); put("deliveryChannel", canal)
        telefonoE164?.let { put("recipientPhone", it) }; correo?.let { put("recipientEmail", it) }
    }.toString(), listOf("gift-cards", giftCardId, "change-destination"), gerente = true, parsear = GiftCardsApi::parsearReenvio)
    suspend fun revelar(venueId: String, giftCardId: String, operationKey: String, motivo: String, deGerente: Boolean): Respuesta<CodigoRevelado> = pedir(venueId, buildJsonObject {
        put("operationKey", operationKey); put("motivo", motivo)
    }.toString(), listOf("gift-cards", giftCardId, if (deGerente) "reveal-manager" else "reveal"), gerente = deGerente, parsear = GiftCardsApi::parsearRevelado)
    suspend fun revelarCuenta(venueId: String, orderId: String, operationKey: String, autorizacion: String? = null): Respuesta<List<CodigoRevelado>> = pedir(venueId, operacion(operationKey, autorizacion), listOf("gift-cards", "orders", orderId, "reveal")) {
        GiftCardsApi.json.parseToJsonElement(it).jsonObject.getValue("tarjetas").jsonArray.map { card -> GiftCardsApi.parsearRevelado(card.toString()) }
    }
    suspend fun pedirCodigo(venueId: String, telefonoE164: String): Respuesta<Unit> = pedir(venueId, buildJsonObject { put("phone", telefonoE164) }.toString(), listOf("gift-cards", "phone", "request")) { confirmar(it, "enviado") }
    suspend fun verificarCodigo(venueId: String, telefonoE164: String, codigo: String): Respuesta<VerificacionPorTelefono> = pedir(venueId, buildJsonObject {
        put("phone", telefonoE164); put("code", codigo)
    }.toString(), listOf("gift-cards", "phone", "verify"), parsear = GiftCardsApi::parsearTelefono)
    // Permisos 4e-3 (hz:1c2e2347:D7): sin token, idénticas a hoy (el 403 abre el teclado de `ForbiddenInterceptor`). Con él, el error
    // se queda en la pantalla y la petición va sellada, por el mismo cliente de gerente.
    suspend fun cancelarVenta(venueId: String, orderId: String, operationKey: String, autorizacion: String? = null,
        sello: Long? = null): Respuesta<List<String>> = pedir(venueId, operacion(operationKey, autorizacion),
        listOf("gift-cards", "orders", orderId, "cancel-sale"), gerente = true, sello = sello, errorLocal = autorizacion != null) {
        GiftCardsApi.json.parseToJsonElement(it).jsonObject.getValue("giftCardIds").jsonArray.map { id -> id.jsonPrimitive.content }
    }
    suspend fun liberarCancelacion(venueId: String, orderId: String, operationKey: String, cancelacionDesde: String? = null,
        autorizacion: String? = null, sello: Long? = null): Respuesta<Unit> = pedir(venueId, buildJsonObject {
        put("operationKey", operationKey); put("confirmacionNoDevuelto", true)
        cancelacionDesde?.let { put("cancelacionDesde", it) }; autorizacion?.let { put("autorizacion", it) }
    }.toString(), listOf("gift-cards", "orders", orderId, "release-cancel"), gerente = true, sello = sello,
        errorLocal = autorizacion != null) { confirmar(it, "released") }

    private fun operacion(llave: String, autorizacion: String? = null) = buildJsonObject {
        put("operationKey", llave); autorizacion?.let { put("autorizacion", it) }
    }.toString()
    private fun confirmar(body: String, campo: String) { check(GiftCardsApi.json.parseToJsonElement(body).jsonObject.getValue(campo).jsonPrimitive.boolean) }
    private fun url(venueId: String, ruta: List<String>): HttpUrl {
        val base = if (BuildConfig.DEBUG) System.getProperty("avoqado.test.baseUrl") ?: ApiConstants.BASE_URL else ApiConstants.BASE_URL
        return base.trimEnd('/').toHttpUrl().newBuilder().addPathSegment("mobile").addPathSegment("venues").addPathSegment(venueId).apply { ruta.forEach { segmento -> addPathSegment(segmento) } }.build()
    }
    private suspend fun <T> pedir(venueId: String, cuerpo: String?, ruta: List<String>, gerente: Boolean = false, sello: Long? = null,
        errorLocal: Boolean = !gerente, parsear: (String) -> T): Respuesta<T> {
        val request = Request.Builder().url(url(venueId, ruta)).apply {
            if (errorLocal) header(ForbiddenInterceptor.LOCAL_ERROR_HEADER, "1")
            if (cuerpo != null) post(cuerpo.toRequestBody(tipoJson))
        }.conSello(sello).build()
        val result = try { (if (gerente) clienteDeGerente else clienteDeCaja).newCall(request).respuesta() }
        catch (_: IOException) { return Respuesta.SinRespuesta }
        return when (result) {
            is Respuesta.Ok -> runCatching<Respuesta<T>> { Respuesta.Ok(parsear(result.valor.toString())) }.getOrDefault(Respuesta.SinRespuesta)
            is Respuesta.Rechazo -> result
            Respuesta.SinRespuesta -> Respuesta.SinRespuesta
        }
    }
    private suspend fun Call.respuesta(): Respuesta<JsonObject> = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancelarPorAbandono(it) }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { cont.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use { GiftCardsApi.clasificar(it.code, it.header("Content-Type"), it.header("ngrok-error-code"), it.body?.string().orEmpty()) }
                    cont.resume(result)
                } catch (e: IOException) { cont.resumeWithException(e) }
            }
        })
    }
}
