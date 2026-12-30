package com.avoqado.pos.areatickets.data

import android.util.Log
import com.avoqado.pos.areatickets.domain.PapelDelAparato
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.ServerErrorText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import retrofit2.HttpException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

class AreaTicketException(
    val code: String,
    override val message: String,
    val retryable: Boolean,
    /** El status HTTP, si vino del servidor (Codex r8: la lectura de «Guardar» distingue el 403). */
    val status: Int? = null,
) : Exception(message) {
    /**
     * Al armar la venta: el SERVIDOR la revisó y dijo que no (un descuento que no se comprueba, un renglón mal, sin permiso para rebajar o
     * regalar). No nació ninguna cuenta y repetir da el mismo «no»: se corrige en el carrito, con los vales todavía en él.
     */
    val ventaRechazada: Boolean get() = code == DESCUENTO_SIN_COMPROBAR || status == 400 || status == 403
}

private val areaTicketErrorJson = Json { ignoreUnknownKeys = true }

/** Estados en los que una sesión de cobro ya no admite más movimientos. */
private val AREA_TICKET_TERMINAL_STATUSES = setOf("PAID", "CANCELLED", "EXPIRED")

/**
 * Si una sesión de cobro todavía sirve para cobrar.
 *
 * Mira DOS cosas, no una: el estado y la caducidad. El venue caduca las sesiones
 * por edad (`checkoutSessionMaxAgeMinutes`) y eso NO se refleja en `status`, que
 * se queda en OPEN. El server manda `expiresAt` justamente para esto.
 *
 * Ante una fecha ilegible devuelve `true`: el server sigue siendo la autoridad y
 * rechazará si de verdad venció. Tirar aquí una sesión buena sería peor.
 */
internal fun isAreaTicketCheckoutUsable(
    status: String,
    expiresAt: String?,
    nowMillis: Long = System.currentTimeMillis(),
): Boolean {
    if (status in AREA_TICKET_TERMINAL_STATUSES) return false
    val expiry = expiresAt?.takeIf { it.isNotBlank() }
        ?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
        ?: return true
    return expiry > nowMillis
}

/** Una venta de vales que ya recibió un abono: el servidor no la deja cancelar (409 `CHECKOUT_HAS_PAYMENT`). */
internal fun AreaTicketCheckout.tieneAbono(): Boolean =
    status == "PARTIALLY_PAID" || (order?.paidAmount?.moneyToCents() ?: 0) > 0

/**
 * La cuenta de estos vales ya la armó un cobro (o la pidió y se perdió la respuesta) y nadie la ha pagado. Sólo sirve dentro de ESE cobro
 * ([AreaTicketSession.cobroQueLaArmo], regla 4): otro cobro, completo o dividido, la suelta y se vuelve a escanear.
 */
internal fun AreaTicketCheckout.armadaSinAbono(cobroQueLaArmo: String?): Boolean =
    (order != null || cobroQueLaArmo != null) && !tieneAbono() && status in setOf("OPEN", "MATERIALIZED")

/** La sesión cambió debajo de esta respuesta (se soltó y se abrió otra): no se aplica a la nueva (regla 3). */
private fun sesionReemplazada() = AreaTicketException(
    "CHECKOUT_SUPERSEDED",
    "La venta de vales cambió mientras se consultaba. Vuelve a intentarlo.",
    true,
)

/** El SERVIDOR no armó la venta: sus vales ya no son los que la caja tiene en pantalla. */
internal const val VALES_CAMBIARON = "CHECKOUT_TICKETS_CHANGED"
/** hz:3d4be3d8:D3: el SERVIDOR no reconoció la firma de un descuento automático; lo revisa antes de armar la venta. */
internal const val DESCUENTO_SIN_COMPROBAR = "AUTO_DISCOUNT_INVALIDO"
internal const val SESION_VENCIDA = "CHECKOUT_SESSION_STALE"
internal const val COBRO_YA_EMPEZO = "CHECKOUT_SESSION_FROZEN"
internal const val VALE_FUERA_DE_LA_VENTA = "AREA_TICKET_NOT_IN_CHECKOUT"
internal const val VALE_EN_OTRA_VENTA = "AREA_TICKET_ALREADY_CLAIMED"
internal const val SIN_CONEXION = "AREA_TICKETS_REQUIRE_CONNECTION"

/** hz:310453f8:D2: no afirma que siga ni que se haya quitado; si sí se quitó, el cobro lo relee antes de ofrecer cómo pagar (hz:afea9bc6:D7). */
const val CAMBIO_DE_VALES_SIN_CONFIRMAR =
    "No hay conexión con Avoqado y no pudimos confirmar el cambio. Revisa la cuenta e inténtalo otra vez."

/** No es un fallo del cobro: la sesión se quedó abierta demasiado tiempo. Lo único que hay que hacer es volver a escanear, y el vale sigue vivo. */
private const val LA_CUENTA_DE_VALES_VENCIO =
    "El cobro de estos vales quedó abierto demasiado tiempo y venció. Vuelve a escanear el vale para cobrarlo — no se cobró nada."

internal fun parseAreaTicketHttpError(body: String?, statusCode: Int): AreaTicketException {
    val apiError = body?.let { raw ->
        runCatching {
            areaTicketErrorJson.decodeFromString<AreaTicketEnvelope<JsonObject>>(raw).error
        }.getOrNull()
    }
    val code = apiError?.code ?: "HTTP_$statusCode"
    val message = when (code) {
        "CHECKOUT_TERMINAL_MISMATCH" ->
            "Esta terminal no funciona como Caja de vales. Escanea el vale en la terminal de Caja o configúrala en Dashboard → Configuración → Vales por área → Terminales."
        SESION_VENCIDA -> LA_CUENTA_DE_VALES_VENCIO
        else -> apiError?.message ?: when (statusCode) {
            401 -> "La sesión venció. Inicia sesión de nuevo."
            // hz:4c6cc82a:D14: a quien ya dieron de baja no es la terminal la que no puede.
            403 -> ServerErrorText.sinAcceso(body) ?: "Esta terminal no tiene permiso para realizar esta operación."
            404 -> "No encontramos ese vale o comprobante en esta sucursal."
            else -> "No se pudo completar la operación de vales."
        }
    }
    return AreaTicketException(
        code = code,
        message = message,
        retryable = apiError?.retryable == true || statusCode >= 500,
        status = statusCode,
    )
}

/** D3: cómo terminó guardar el papel del aparato. */
sealed interface ResultadoPapel {
    data class Guardado(val ajustes: AreaTicketSettingsData) : ResultadoPapel
    data object SinPermiso : ResultadoPapel
    data object SinRed : ResultadoPapel
    data class Rechazado(val mensaje: String) : ResultadoPapel
}

/** Por qué falló la lectura que hace «Guardar» antes del PUT, con el mismo sentido que el PUT (Codex r8). */
fun resultadoDelFallo(error: Throwable): ResultadoPapel = when {
    error !is AreaTicketException || error.code == "AREA_TICKETS_REQUIRE_CONNECTION" -> ResultadoPapel.SinRed
    error.status == 403 && error.code != "AREA_TICKETS_DISABLED" -> ResultadoPapel.SinPermiso
    error.retryable -> ResultadoPapel.SinRed
    else -> ResultadoPapel.Rechazado(error.message)
}

@Singleton
class AreaTicketSession @Inject constructor(
    private val secureStorage: SecureStorage,
) {
    private val _checkout = MutableStateFlow<AreaTicketCheckout?>(null)
    val checkout: StateFlow<AreaTicketCheckout?> = _checkout.asStateFlow()

    private var venueId: String? = secureStorage.areaTicketCheckoutVenueId
    private var createKey: String = secureStorage.areaTicketCreateKey
        ?: UUID.randomUUID().toString().also { secureStorage.areaTicketCreateKey = it }
    private var materializeKey: String = secureStorage.areaTicketMaterializeKey
        ?: UUID.randomUUID().toString().also { secureStorage.areaTicketMaterializeKey = it }

    fun current(): AreaTicketCheckout? = _checkout.value

    /**
     * F1 (vales-ciclo, Codex r4): el apartado guardado al que tiene derecho [ventaDuena]. Tras preparar la creación de OTRA venta, el
     * disco todavía apunta al apartado anterior: esa referencia ya no es de la dueña nueva y una restauración no se la pasa.
     */
    private var refDelDueno: String? = null

    fun update(currentVenueId: String, checkout: AreaTicketCheckout) {
        if (venueId != null && venueId != currentVenueId) clear()
        venueId = currentVenueId
        _checkout.value = checkout
        refDelDueno = checkout.id
        secureStorage.areaTicketCheckoutVenueId = currentVenueId
        secureStorage.areaTicketCheckoutId = checkout.id
    }

    /**
     * Otra sucursal (cambio de local, o entrar a la app y que el login elija otra): se olvida la memoria, pero NO la
     * referencia guardada del apartado de la otra sucursal (Codex r7 #2): va marcada con su sucursal y la restauración filtra
     * por ella, así que una venta con abono vuelve a aparecer al regresar. Una sesión nueva aquí sí la reemplaza.
     */
    fun ensureVenue(currentVenueId: String) {
        if (venueId != null && venueId != currentVenueId) {
            cobroQueLaArmo = null
            ventaDuena = null
            refDelDueno = null
            _checkout.value = null
            createKey = UUID.randomUUID().toString()
            materializeKey = UUID.randomUUID().toString()
            secureStorage.areaTicketCreateKey = createKey
            secureStorage.areaTicketMaterializeKey = materializeKey
        }
        venueId = currentVenueId
    }

    /**
     * 🔴 DINERO. La orden [orderId] de esta sesión ya tiene un abono, aunque esta copia no lo traiga (su relectura tras cobrar
     * pudo fallar). Así el carrito ya no le proyecta los vales (D3, Codex r1). La siguiente respuesta del servidor la pone al día.
     */
    fun marcarConAbono(orderId: String, saldoCents: Int? = null) {
        val actual = _checkout.value ?: return
        val orden = actual.order ?: return
        if (orden.id != orderId) return
        // El saldo que dejó el cobro (el «Saldo pendiente» del carrito): el aviso «Cobrar saldo» lo enseña aunque esta copia
        // sea de antes del abono (regla 10).
        // Nunca sube un saldo que ya se sabía menor (la respuesta tardía de un abono tras otro abono, Codex r8 #2).
        val saldoConocido = orden.remainingBalance.moneyToCents().takeIf { actual.tieneAbono() && it > 0 }
        val conSaldo = saldoCents?.takeIf { it > 0 && (saldoConocido == null || it < saldoConocido) }?.let { saldo ->
            val total = orden.total.moneyToCents()
            orden.copy(remainingBalance = centsToMoney(saldo), paidAmount = centsToMoney((total - saldo).coerceAtLeast(0)))
        } ?: orden
        _checkout.value = actual.copy(status = "PARTIALLY_PAID", order = conSaldo)
    }

    /**
     * 🔴 DINERO (regla 8, rediseño r7, 21-oct). La venta del carrito (`CartState.identidadDeVenta`) que abrió este apartado.
     * Sus vales sólo se proyectan a esa venta: si el carrito empezó otra (vaciar, cobrar, guardar, cualquier reemplazo), el
     * apartado sin abono quedó soltado y se cancela en cuanto se pueda; nunca vuelve a aparecer en la venta siguiente. Sólo en
     * memoria: tras reiniciar no se sabe y lo adopta el carrito al restaurar.
     */
    var ventaDuena: String? = null
        private set

    fun anotarVentaDuena(venta: String) { ventaDuena = venta }

    /**
     * Regla 8 (Codex r7 #3): la venta [venta] va a pedir un vale sin apartado en memoria. Si la última que pidió fue OTRA, su
     * creación pudo quedar en el servidor sin respuesta: se pide con llave nueva para no recibir aquel apartado (que el
     * servidor suelta solo al vencer: nunca se armó). Desde aquí el apartado es de [venta].
     */
    fun prepararCreacionPara(venta: String) {
        if (_checkout.value == null && ventaDuena != null && ventaDuena != venta) {
            createKey = UUID.randomUUID().toString()
            materializeKey = UUID.randomUUID().toString()
            secureStorage.areaTicketCreateKey = createKey
            secureStorage.areaTicketMaterializeKey = materializeKey
            refDelDueno = null // F1: lo guardado en disco era de la otra venta
        }
        // F1: la primera venta que reclama tras reiniciar hereda la referencia guardada (es la del carrito que vuelve).
        if (ventaDuena == null) refDelDueno = secureStorage.areaTicketCheckoutId
        if (ventaDuena == null || _checkout.value == null) ventaDuena = venta
    }

    /**
     * F1 (vales-ciclo, Codex r3/r4): la restauración que pide [venta] aparta al dueño ANTES de preguntar. Sin dueño, [venta] lo es y
     * tiene derecho a la referencia guardada [checkoutId]. Con dueño, sigue siendo de ese dueño sólo si esa referencia es la suya.
     * null = no se restaura (la referencia quedó de una venta anterior).
     */
    fun reservarParaRestaurar(venta: String, checkoutId: String): String? {
        val duena = ventaDuena ?: run {
            ventaDuena = venta
            refDelDueno = checkoutId
            return venta
        }
        return duena.takeIf { refDelDueno == checkoutId }
    }

    /**
     * 🔴 DINERO. El cobro (cada vez que se abre la pantalla de cobro) que pidió armar la orden de esta sesión. Se anota ANTES
     * de pedirlo: si la respuesta se pierde, el servidor ya pudo armarla. Una orden armada sin abono sólo sirve dentro de ESE
     * cobro (reintentar tras una tarjeta rechazada); en otro, el carrito pudo cambiar de cualquier forma (un producto, un
     * importe libre, la nota) y se suelta. Sólo en memoria a propósito: tras reiniciar no se sabe y también se suelta
     * (regla 4, rediseño tras Codex r3 #1, 20-oct: comparar la cuenta dejaba fuera los importes libres).
     */
    var cobroQueLaArmo: String? = null
        private set

    fun anotarCobroQueLaArmo(cobroId: String) { cobroQueLaArmo = cobroId }

    /**
     * 🔴 DINERO (hz:afea9bc6:D7). El apartado al que se le pidió un cambio (escanear, quitar, bajar piezas) que se quedó sin respuesta: el
     * SERVIDOR pudo hacerlo y esta copia no lo sabe. El cobro pregunta antes de ofrecer cómo pagar, y sólo esa pregunta lo borra: el latido
     * automático u otro cambio pudieron salir antes que él. No se repite ni se arma la cuenta antes: repetirlo revivía cambios que la cajera ya había corregido, y
     * armarla la dejaba cobrable en otra caja (Codex r3 y r4). Sólo en memoria: tras reiniciar, la copia se lee del SERVIDOR.
     */
    @Volatile
    var cambioSinRespuesta: String? = null
        private set

    /** Sólo la cuenta vigente: el error tardío de la venta anterior no borra la marca de ésta (Codex r5 #1). */
    fun anotarCambioSinRespuesta(checkoutId: String) { if (_checkout.value?.id == checkoutId) cambioSinRespuesta = checkoutId }

    fun olvidarCambioSinRespuesta() { cambioSinRespuesta = null }

    /** hz:310453f8:D2: el SERVIDOR dijo que NO la armó (`CHECKOUT_TICKETS_CHANGED`): el siguiente cobro la arma sin volver a escanear. */
    fun noSeArmo(checkoutId: String) { if (_checkout.value?.id == checkoutId) cobroQueLaArmo = null }

    /**
     * Adopta la sesión que devolvió una restauración sólo si nadie puso otra mientras tanto y sigue siendo la persistida
     * (Codex r3 #4): la restauración tardía de A no pisa la sesión B.
     */
    fun adoptarRestaurada(currentVenueId: String, checkout: AreaTicketCheckout): Boolean {
        val actual = _checkout.value
        if (actual != null) return actual.id == checkout.id && updateIf(checkout.id, currentVenueId, checkout)
        if (persistedCheckoutId(currentVenueId) != checkout.id) return false
        update(currentVenueId, checkout)
        return true
    }

    fun createIdempotencyKey(): String = createKey
    fun materializeIdempotencyKey(): String = materializeKey
    fun persistedCheckoutId(currentVenueId: String): String? =
        secureStorage.areaTicketCheckoutId.takeIf {
            secureStorage.areaTicketCheckoutVenueId == currentVenueId
        }

    /** Olvida la sesión sólo si sigue siendo [checkoutId]: la respuesta tardía de la sesión A nunca borra la B (regla 3). */
    fun clearIf(checkoutId: String, vencida: Boolean = false) {
        if (_checkout.value?.id == checkoutId) clear(vencida)
    }

    /** hz:4683c57c:D1: la última sesión terminó porque venció, no porque se cobró o se canceló. Lo lee el carrito al sacar sus vales. */
    var terminoVencida = false
        private set

    /**
     * Pone al día la sesión sólo si sigue siendo la misma; `false` si ya es otra (regla 3) o si la respuesta es más vieja que
     * la copia (regla 7, Codex r6 #6): una versión menor, o una copia «sin abono» sobre una que ya lo tiene. El SERVIDOR nunca
     * quita un abono (devolverlo deja el pago COMPLETED), así que sólo un estado final la reemplaza.
     */
    fun updateIf(checkoutId: String, currentVenueId: String, checkout: AreaTicketCheckout): Boolean {
        val actual = _checkout.value
        if (actual?.id != checkoutId) return false
        if (checkout.version < actual.version) return false
        if (actual.tieneAbono() && !checkout.tieneAbono() && checkout.status !in AREA_TICKET_TERMINAL_STATUSES) return false
        // Un abono manual del panel no sube la versión (Codex r7 #7): con la misma versión, lo pagado sólo crece.
        if (checkout.version == actual.version && checkout.status !in AREA_TICKET_TERMINAL_STATUSES &&
            (checkout.order?.paidAmount?.moneyToCents() ?: 0) < (actual.order?.paidAmount?.moneyToCents() ?: 0)
        ) return false
        update(currentVenueId, checkout)
        return true
    }

    fun clear(vencida: Boolean = false) {
        terminoVencida = vencida
        cobroQueLaArmo = null
        ventaDuena = null
        refDelDueno = null
        venueId = null
        _checkout.value = null
        createKey = UUID.randomUUID().toString()
        materializeKey = UUID.randomUUID().toString()
        secureStorage.areaTicketCheckoutId = null
        secureStorage.areaTicketCheckoutVenueId = null
        secureStorage.areaTicketCreateKey = createKey
        secureStorage.areaTicketMaterializeKey = materializeKey
    }
}

@Singleton
class AreaTicketRepository @Inject constructor(
    private val api: ApiService,
    private val secureStorage: SecureStorage,
    val session: AreaTicketSession,
    private val payloadCache: PayloadCache,
) {
    private fun venueId(): String =
        secureStorage.venueId ?: throw AreaTicketException("VENUE_REQUIRED", "Selecciona una sucursal antes de continuar.", false)

    private fun <T> AreaTicketEnvelope<T>.unwrap(): T {
        if (success && data != null) return data
        val failure = error
        throw AreaTicketException(
            code = failure?.code ?: "AREA_TICKET_REQUEST_FAILED",
            message = failure?.message ?: "No se pudo completar la operación de vales.",
            retryable = failure?.retryable == true,
        )
    }

    private suspend fun <T> request(block: suspend () -> AreaTicketEnvelope<T>): T =
        try {
            block().unwrap()
        } catch (error: HttpException) {
            throw parseAreaTicketHttpError(
                body = error.response()?.errorBody()?.string(),
                statusCode = error.code(),
            )
        } catch (error: java.io.IOException) {
            // V7 mantiene los vales multi-dispositivo online por diseño. No se
            // finge una emisión local que la caja de otra tablet no podría
            // resolver ni cobrar de forma autoritativa.
            throw AreaTicketException(
                code = SIN_CONEXION,
                message = "Los vales por área requieren conexión con Avoqado. El POS normal sigue disponible; reintenta el vale cuando vuelva el servidor.",
                retryable = true,
            )
        }

    /**
     * D3 (Codex final r2 #2): sube al empezar y al terminar cada guardado del papel. Una consulta de ajustes que salió antes
     * (con el papel viejo) y llega después ya no escribe la caché: sin red, Cobrar la recuperaría.
     * ponytail: dos `save` que se cruzan en el disco no se ordenan entre sí; el del guardado sale después y gana en la práctica.
     */
    @Volatile private var versionDelPapel = 0

    /**
     * Lo último que dijo el servidor del papel: un guardado o una consulta que no quedó vencida (Codex r9 R1: un GET posterior
     * al PUT también cuenta). Null mientras un guardado vuela o si falló. Lo recibe la consulta vencida.
     */
    @Volatile private var papelGuardado: AreaTicketSettingsData? = null

    /** La última copia del servidor en ESTE negocio (Codex r8 #1: un Cobrar recién creado arranca con ella). */
    fun ajustesGuardados(venueId: String?): AreaTicketSettingsData? = papelGuardado?.takeIf { it.venueId == venueId }

    /** [soloServidor]: sin la copia de sin red (lo pide «Guardar» del papel para no pisar un cambio del panel, Codex r6). */
    suspend fun settings(soloServidor: Boolean = false): AreaTicketSettingsData {
        val venueId = venueId()
        session.ensureVenue(venueId)
        val version = versionDelPapel
        return try {
            val settings = request { api.getAreaTicketSettings(venueId) }
            // Codex final r3: vencida, devuelve lo guardado (como iOS); con su roleChoicePending viejo la compuerta volvía a preguntar.
            if (versionDelPapel != version) return papelGuardado?.takeIf { it.venueId == venueId } ?: settings
            papelGuardado = settings
            settings.also {
                payloadCache.save(
                    PayloadCache.TYPE_AREA_TICKET_SETTINGS,
                    venueId,
                    areaTicketErrorJson.encodeToString(AreaTicketSettingsData.serializer(), it),
                )
            }
        } catch (error: Exception) {
            if (soloServidor || (error is AreaTicketException && !error.retryable)) throw error

            val cached = payloadCache.load(PayloadCache.TYPE_AREA_TICKET_SETTINGS, venueId)
                ?: throw error
            runCatching {
                areaTicketErrorJson.decodeFromString<AreaTicketSettingsData>(cached.json)
            }.onSuccess {
                Log.d(
                    TAG,
                    "🗂️ Configuración de vales hidratada del cache (hace ${cached.ageMinutes} min)",
                )
            }.map {
                // Codex r8: un guardado del papel que terminó mientras se leía el disco gana sobre esa copia.
                if (versionDelPapel != version) papelGuardado?.takeIf { g -> g.venueId == venueId } ?: it else it
            }.getOrElse { throw error }
        }
    }

    /**
     * D3: guarda en el servidor el papel de ESTE aparato en los vales. Online-only a propósito: sin red no se encola
     * (lo único que cuenta es lo que guardó el servidor). Al guardar, la caché de ajustes queda con la respuesta.
     */
    /** [sello]: la generación de la sesión que tocó «Guardar»; si al volver ya es otra, la respuesta no queda como copia (Codex r9 #5). */
    suspend fun guardarPapel(venueId: String, terminalId: String, eleccion: PapelDelAparato, sello: Long? = null): ResultadoPapel {
        val cuerpo = when (eleccion) {
            PapelDelAparato.Cobra -> JsonObject(mapOf("role" to JsonPrimitive("CHECKOUT")))
            is PapelDelAparato.EmiteVales ->
                JsonObject(mapOf("role" to JsonPrimitive("ISSUE"), "fulfillmentAreaId" to JsonPrimitive(eleccion.areaId)))
            PapelDelAparato.Entrega, PapelDelAparato.SinElegir -> return ResultadoPapel.Rechazado("Elige una opción.")
        }
        versionDelPapel++
        papelGuardado = null
        return try {
            val ajustes = api.setAreaTicketRole(venueId, terminalId, cuerpo).unwrap()
            versionDelPapel++
            if (sello == null || secureStorage.generacion == sello) {
                papelGuardado = ajustes
                payloadCache.save(
                    PayloadCache.TYPE_AREA_TICKET_SETTINGS,
                    venueId,
                    areaTicketErrorJson.encodeToString(AreaTicketSettingsData.serializer(), ajustes),
                )
            }
            ResultadoPapel.Guardado(ajustes)
        } catch (error: HttpException) {
            val rechazo = parseAreaTicketHttpError(error.response()?.errorBody()?.string(), error.code())
            if (error.code() == 403 && rechazo.code != "AREA_TICKETS_DISABLED") ResultadoPapel.SinPermiso
            else ResultadoPapel.Rechazado(rechazo.message)
        } catch (error: AreaTicketException) {
            ResultadoPapel.Rechazado(error.message)
        } catch (error: java.io.IOException) {
            ResultadoPapel.SinRed
        }
    }

    /**
     * D2: apaga o prende la comanda del área que ESTE aparato emite. Online-only, como el papel: sin red no se encola. La
     * respuesta (los ajustes ya actualizados) queda como copia, igual que al guardar el papel.
     */
    suspend fun cambiarComandaDelArea(venueId: String, areaId: String, manda: Boolean, sello: Long? = null): ResultadoPapel {
        versionDelPapel++
        papelGuardado = null
        return try {
            val ajustes = api.setAreaComanda(
                venueId,
                areaId,
                JsonObject(mapOf("sendsComanda" to JsonPrimitive(manda))),
                sello?.let { com.avoqado.pos.core.data.network.SelloDePeticion(it) },
            ).unwrap()
            versionDelPapel++
            if (sello == null || secureStorage.generacion == sello) {
                papelGuardado = ajustes
                payloadCache.save(
                    PayloadCache.TYPE_AREA_TICKET_SETTINGS,
                    venueId,
                    areaTicketErrorJson.encodeToString(AreaTicketSettingsData.serializer(), ajustes),
                )
            }
            ResultadoPapel.Guardado(ajustes)
        } catch (error: HttpException) {
            val rechazo = parseAreaTicketHttpError(error.response()?.errorBody()?.string(), error.code())
            if (error.code() == 403 && rechazo.code != "AREA_TICKETS_DISABLED" && rechazo.code != "AREA_NOT_OF_THIS_DEVICE") ResultadoPapel.SinPermiso
            else ResultadoPapel.Rechazado(rechazo.message)
        } catch (error: AreaTicketException) {
            ResultadoPapel.Rechazado(error.message)
        } catch (error: java.io.IOException) {
            ResultadoPapel.SinRed
        }
    }

    /** [venta]: la venta del carrito que pide la restauración; null = la recuperación del cobro, que no proyecta nada. */
    suspend fun restore(venta: String? = null): AreaTicketCheckout? {
        val venueId = venueId()
        session.ensureVenue(venueId)
        // También la que ya está en memoria: una sesión puede vencer con la app
        // abierta y el carrito a la vista. Devolverla sin mirar la caducidad era
        // el mismo error, sólo que sin reinicio de por medio.
        session.current()?.let { current ->
            if (isAreaTicketCheckoutUsable(current.status, current.expiresAt)) return current
            // hz:4683c57c:D1: con sus vales en la cuenta de ESTA venta no la tira el reloj de la tablet. Tras 5 min en otra pantalla el SERVIDOR
            // todavía la revive con el latido, que sale al volver a «Cobrar»; si ya no, el latido lo dice.
            val laDecideElLatido = venta != null && venta == (session.ventaDuena ?: venta) &&
                current.status == "OPEN" && current.tickets.isNotEmpty() && !current.pudoArmarse()
            return if (laDecideElLatido) current else descartarVencida(current)
        }
        val checkoutId = session.persistedCheckoutId(venueId) ?: return null
        // F1 (vales-ciclo, Codex r3): el dueño se aparta ANTES de preguntar. Si mientras tanto otra venta pide un vale, ya no hereda
        // este apartado (crear con otro dueño rota la llave) y la respuesta, al volver, no se instala encima de ella.
        val reservada = venta?.let { session.reservarParaRestaurar(it, checkoutId) ?: return null }
        return runCatching {
            request { api.getAreaTicketCheckout(venueId, checkoutId) }.checkout
        }.getOrElse {
            return null
        }.also { checkout ->
            if (reservada != null && session.ventaDuena != reservada) return null
            // Antes esto sólo miraba `status`, y la caducidad del venue NO se refleja
            // ahí: una sesión de la madrugada seguía en OPEN y volvía como carrito
            // cobrable. El cajero se enteraba al pulsar Cobrar —con el cliente
            // enfrente— porque el server la rechazaba con CHECKOUT_SESSION_STALE.
            if (!session.adoptarRestaurada(venueId, checkout)) return session.current()
        }.let { checkout ->
            if (isAreaTicketCheckoutUsable(checkout.status, checkout.expiresAt)) checkout else descartarVencida(checkout)
        }
    }

    /**
     * 🔴 DINERO (regla 2 de la pasada, Codex r2 #2, 20-oct). Una sesión se olvida sólo si el servidor dice que murió. Una
     * vencida por reloj SIN orden la libera el servidor solo; pero CON orden armada el servidor nunca la libera por fecha
     * (`releaseExpiredClaims` sólo mira OPEN): olvidarla dejaba los vales atorados. Se suelta, y sin red se conserva para
     * reintentar. Con abono el servidor no la suelta (409) y también se conserva.
     */
    private suspend fun descartarVencida(checkout: AreaTicketCheckout): AreaTicketCheckout? {
        if (checkout.status in AREA_TICKET_TERMINAL_STATUSES || !checkout.pudoArmarse()) {
            session.clearIf(checkout.id, vencida = true)
            return null
        }
        runCatching { cancel(soloSi = checkout.id) }
            .onFailure { Log.w(TAG, "No se pudo soltar el apartado vencido ${checkout.id}: ${it.message}") }
        return null
    }

    /**
     * Sin orden conocida PERO pedida en este proceso (Codex r3 #3): la respuesta pudo perderse con la orden ya armada en el servidor, que
     * no la libera por fecha. Se suelta igual que una armada.
     */
    private fun AreaTicketCheckout.pudoArmarse() = order != null || session.cobroQueLaArmo != null

    /** Terminó por tiempo: venció, o se soltó cuando ya se le había pasado, la suelte quien la suelte y lo sepa primero quien lo sepa. */
    private fun AreaTicketCheckout.vencio(final: String) =
        final == "EXPIRED" || final == "CANCELLED" && !isAreaTicketCheckoutUsable(status, expiresAt)

    suspend fun resolveCheckoutScan(code: String): AreaTicketScanData =
        request { api.resolveAreaTicketScan(venueId(), ScanRequest(code.trim(), "CHECKOUT")) }

    /**
     * hz:4683c57c:D1: si contesta que la cuenta venció, se pregunta ahí mismo cómo quedó. Con vales adentro no se reintenta: el siguiente disparo
     * entra (el latido todavía la revive) o sale el aviso (ya murió). Sin vales no hay nada que avisar (hz:310453f8:D2: quitar el último la
     * deja abierta y sin latido) y se manda otra vez, una sola, en ésa o en una nueva.
     * 🔴 Después de esperar, la cuenta de ahora puede ser la de la venta siguiente, y la que parece vacía puede no estarlo (Codex r2 a r4).
     */
    suspend fun addTicket(code: String): AreaTicketCheckout {
        val cuenta = session.current()
        val duena = session.ventaDuena
        return try {
            agregarVale(code)
        } catch (error: AreaTicketException) {
            val pasada = session.current()?.takeIf { error.code == SESION_VENCIDA && it.id == cuenta?.id } ?: throw error
            runCatching { preguntarComoQuedo(pasada) }
            val sigueSiendoLaSuya = session.current()?.id in listOf(null, pasada.id) && session.ventaDuena in listOf(null, duena)
            if (pasada.tickets.isNotEmpty() || !sigueSiendoLaSuya) throw error
            duena?.let(session::anotarVentaDuena)
            agregarVale(code)
        }
    }

    private suspend fun agregarVale(code: String): AreaTicketCheckout {
        val venueId = venueId()
        session.ensureVenue(venueId)
        val checkout = session.current() ?: run {
            val llave = session.createIdempotencyKey()
            request { api.createAreaTicketCheckout(venueId, IdempotentRequest(llave)) }.checkout.also { creada ->
                // Regla 3 (Codex r4 #5): una creación que llega tarde (su sesión ya se soltó: la llave cambió, o ya hay otra)
                // no reemplaza a la vigente.
                if (session.createIdempotencyKey() != llave || session.current()?.let { it.id != creada.id } == true) {
                    throw sesionReemplazada()
                }
                // J9 (vales-ciclo r0): otra creación con la misma llave ya instaló ESTE apartado (quizá con vales agregados):
                // esta respuesta, más vieja, pasa por la guarda de versión. Directo sólo con la sesión vacía.
                if (session.current() == null) session.update(venueId, creada) else session.updateIf(creada.id, venueId, creada)
            }
        }

        if (checkout.status != "OPEN") {
            val mensaje = if (checkout.tieneAbono()) {
                "Hay una venta de vales con un abono: cobra su saldo pendiente antes de escanear otro vale."
            } else {
                "La sesión de vales ya no admite cambios."
            }
            throw AreaTicketException("CHECKOUT_SESSION_FROZEN", mensaje, false)
        }
        val updated = cambiando(checkout.id) {
            request { api.addAreaTicketToCheckout(venueId, checkout.id, AddTicketRequest(code.trim(), UUID.randomUUID().toString())) }.checkout
        }
        return laMasNueva(checkout.id, venueId, updated)
    }

    /** El cambio se hizo. Si un latido ya trajo algo más nuevo de ESTA cuenta, vale esa copia (también lo trae); si ya es otra, no. */
    private fun laMasNueva(checkoutId: String, venueId: String, updated: AreaTicketCheckout): AreaTicketCheckout =
        if (session.updateIf(checkoutId, venueId, updated)) updated
        else session.current()?.takeIf { it.id == checkoutId } ?: throw sesionReemplazada()

    /** hz:afea9bc6:D7: anota el cambio que falló sin que el SERVIDOR dijera que no (sin red, respuesta perdida, un 5xx, la pantalla que se fue). */
    private suspend fun cambiando(checkoutId: String, pedir: suspend () -> AreaTicketCheckout): AreaTicketCheckout = try {
        pedir().also {
            // Lo hizo, y la cuenta venció antes de contestar: viene sin vales, y pintarla los sacaba callados (hz:4683c57c:D1).
            if (it.status == "EXPIRED") {
                session.clearIf(checkoutId, vencida = true)
                throw AreaTicketException(SESION_VENCIDA, LA_CUENTA_DE_VALES_VENCIO, false)
            }
        }
    } catch (error: Throwable) {
        val dijoQueNo = error is AreaTicketException && error.code != SIN_CONEXION && (error.status ?: 0) < 500
        if (!dijoQueNo) session.anotarCambioSinRespuesta(checkoutId)
        throw error
    }

    /**
     * hz:afea9bc6:D7: cómo quedó la cuenta tras un cambio sin respuesta. Se pregunta con el latido y no leyéndola: la vencida se lee todavía «OPEN», y
     * si venció lo decide el reloj del SERVIDOR, no el de la tablet. «Venció» también lo contesta al cruzarse con el latido automático, así que se
     * pregunta otra vez. La que de verdad murió contesta entonces «EXPIRED» y el latido la olvida: se dice que venció, no que «cambió» (Codex r4 a r6).
     */
    suspend fun comprobarCambioSinRespuesta(checkoutId: String) {
        session.olvidarCambioSinRespuesta() // antes de preguntar: un cambio que se pierda mientras tanto vuelve a anotarse
        try {
            preguntarComoQuedo()
            if (session.current()?.id != checkoutId) throw AreaTicketException(SESION_VENCIDA, LA_CUENTA_DE_VALES_VENCIO, false)
        } catch (error: Throwable) {
            session.anotarCambioSinRespuesta(checkoutId)
            throw error
        }
    }

    suspend fun removeTicket(ticketId: String): AreaTicketCheckout {
        val llave = IdempotentRequest(UUID.randomUUID().toString())
        return cambiarLosVales { venueId, checkoutId -> api.removeAreaTicketFromCheckout(venueId, checkoutId, ticketId, llave) }
    }

    /** hz:310453f8:D2: deja [piezas] en un renglón del vale; 0 lo quita sin llevarse el vale completo. */
    suspend fun fijarPiezas(ticketId: String, lineId: String, piezas: Int): AreaTicketCheckout =
        cambiarLosVales { venueId, checkoutId ->
            api.setAreaTicketLineQuantity(venueId, checkoutId, ticketId, lineId, PiezasDelRenglonRequest(piezas))
        }

    /**
     * hz:310453f8:D2. Quitar algo de los vales, con alguien esperando: si no contesta en [PLAZO_POR_INTENTO_MS] o se cae la red, se manda
     * UNA vez más la MISMA petición (repetirla deja lo mismo en el SERVIDOR). Así una respuesta perdida termina en lo que pidió la cajera.
     */
    private suspend fun cambiarLosVales(
        pedir: suspend (venueId: String, checkoutId: String) -> AreaTicketEnvelope<CheckoutData>,
    ): AreaTicketCheckout {
        val venueId = venueId()
        val checkout = session.current()
            ?: throw AreaTicketException("CHECKOUT_NOT_FOUND", "No hay una sesión de vales abierta.", false)
        suspend fun intento(): AreaTicketCheckout? = kotlinx.coroutines.withTimeoutOrNull(PLAZO_POR_INTENTO_MS) {
            try {
                cambiando(checkout.id) { request { pedir(venueId, checkout.id) }.checkout }
            } catch (error: AreaTicketException) {
                when (error.code) {
                    SIN_CONEXION -> null
                    // Tras un corte de más de 2 min la sesión venció, pero el latido la revive mientras sea joven. Si ya murió, el
                    // latido la olvida y se dice que venció.
                    SESION_VENCIDA -> {
                        runCatching { heartbeat(checkout) }
                        if (session.current()?.id == checkout.id) null else throw error
                    }
                    else -> throw error
                }
            }
        }
        val updated = intento() ?: intento() ?: throw AreaTicketException(SIN_CONEXION, CAMBIO_DE_VALES_SIN_CONFIRMAR, true)
        return laMasNueva(checkout.id, venueId, updated)
    }

    /**
     * El latido, y otra vez si contesta «ya venció»: la primera respuesta termina la cuenta que de verdad venció y la segunda lo dice
     * («EXPIRED»); si sólo se cruzó con otro cambio, la segunda la encuentra viva. Las dos preguntan por la MISMA [cuenta] (Codex r3 #1).
     */
    suspend fun preguntarComoQuedo(cuenta: AreaTicketCheckout? = session.current()): AreaTicketCheckout? =
        try { heartbeat(cuenta) } catch (error: AreaTicketException) { if (error.code == SESION_VENCIDA) heartbeat(cuenta) else throw error }

    suspend fun heartbeat(cuenta: AreaTicketCheckout? = session.current()): AreaTicketCheckout? {
        val venueId = venueId()
        val checkout = cuenta ?: return null
        val updated = request {
            api.heartbeatAreaTicketCheckout(
                venueId,
                checkout.id,
                IdempotentRequest(UUID.randomUUID().toString()),
            )
        }.checkout
        // Terminada (pagada, cancelada o vencida): se olvida y el carrito saca sus vales; proyectarla los volvía a meter.
        if (updated.status in AREA_TICKET_TERMINAL_STATUSES) {
            session.clearIf(checkout.id, vencida = checkout.vencio(updated.status))
            return null
        }
        return updated.takeIf { session.updateIf(checkout.id, venueId, it) }
    }

    suspend fun materialize(
        normalItems: List<NormalCheckoutItem>,
        customerName: String?,
        note: String?,
        cobroId: String,
        objetivo: AreaTicketCheckout? = session.current(),
        llave: String = session.materializeIdempotencyKey(),
        negocio: String? = null,
        cobroQueLaArmo: String? = session.cobroQueLaArmo,
        /** hz:310453f8:D2: los renglones de vale que la caja tiene en pantalla; el SERVIDOR no arma la venta si ya son otros. */
        enPantalla: List<RenglonEnPantalla>? = null,
    ): AreaTicketCheckout {
        val venueId = negocio ?: venueId()
        val checkout = objetivo
            ?: throw AreaTicketException("CHECKOUT_NOT_FOUND", "No hay una sesión de vales abierta.", false)
        // 🔴 DINERO (regla 4, Codex r2 #1 y r3 #1, 20-oct). Una orden ya armada sólo se reusa dentro del cobro que la armó. Si
        // el cajero salió sin red (no se pudo soltar) y luego cambió el carrito, reusarla cobraba la orden vieja y lo nuevo se
        // quedaba fuera. Otro cobro, o desconocido (tras reiniciar) ⇒ se suelta y se vuelve a escanear. Con abono no: la venta
        // sigue por su saldo (quien llama exige que el carrito continúe esa orden). Con un pago en confirmación tampoco.
        if (cobroQueLaArmo != cobroId && checkout.armadaSinAbono(cobroQueLaArmo)) {
            cancel(soloSi = checkout.id)
            throw AreaTicketException(
                "CHECKOUT_CART_CHANGED",
                "La cuenta cambió después de preparar el cobro de los vales. Vuelve a escanear el vale; no se cobró nada.",
                false,
            )
        }
        if (checkout.order != null) return checkout

        if (session.current()?.id == checkout.id) session.anotarCobroQueLaArmo(cobroId)
        val updated = try {
            request {
                api.materializeAreaTicketCheckout(
                    venueId,
                    checkout.id,
                    MaterializeCheckoutRequest(
                        idempotencyKey = llave,
                        normalItems = normalItems,
                        customerName = customerName,
                        note = note,
                        expectedAreaTicketLines = enPantalla,
                    ),
                )
            }.checkout
        } catch (error: AreaTicketException) {
            if (error.code == VALES_CAMBIARON || error.ventaRechazada) session.noSeArmo(checkout.id)
            throw error
        }
        session.updateIf(checkout.id, venueId, updated)
        return updated
    }

    suspend fun refresh(objetivo: AreaTicketCheckout? = session.current(), negocio: String? = null): AreaTicketCheckout? {
        val venueId = negocio ?: venueId()
        val checkout = objetivo ?: return null
        val updated = request { api.getAreaTicketCheckout(venueId, checkout.id) }.checkout
        if (updated.status in AREA_TICKET_TERMINAL_STATUSES) {
            session.clearIf(checkout.id, vencida = checkout.vencio(updated.status))
            return updated
        }
        session.updateIf(checkout.id, venueId, updated)
        return updated
    }

    /** [soloSi]: suelta sólo si el apartado vigente sigue siendo ése (regla 9: un cobro nunca suelta el apartado de otro). */
    suspend fun cancel(soloSi: String? = null): AreaTicketCheckout? {
        val venueId = venueId()
        val checkout = session.current() ?: return null
        if (soloSi != null && checkout.id != soloSi) return null
        val updated = request {
            api.cancelAreaTicketCheckout(
                venueId,
                checkout.id,
                IdempotentRequest(UUID.randomUUID().toString()),
            )
        }.checkout
        session.clearIf(checkout.id, vencida = checkout.vencio(updated.status))
        return updated
    }

    suspend fun issue(
        lines: List<IssueAreaTicketLineRequest>,
        idempotencyKey: String = UUID.randomUUID().toString(),
    ): AreaTicket =
        request {
            api.issueAreaTicket(
                venueId(),
                IssueAreaTicketRequest(idempotencyKey, lines),
            )
        }.ticket

    suspend fun recordPrint(
        ticketId: String,
        printed: Boolean,
        reprint: Boolean = false,
        reason: String? = null,
        errorCode: String? = null,
        idempotencyKey: String = UUID.randomUUID().toString(),
    ) {
        val auditReason = normalizeAreaTicketPrintReason(reprint, reason)
        request {
            api.recordAreaTicketPrintAttempt(
                venueId(),
                ticketId,
                PrintAttemptRequest(
                    idempotencyKey = idempotencyKey,
                    status = if (printed) "PRINTED" else "FAILED",
                    kind = if (reprint) "REPRINT" else "ORIGINAL",
                    reason = auditReason,
                    errorCode = errorCode,
                ),
            )
        }
    }

    suspend fun pendingDelivery(cursor: String? = null): PendingFulfillmentData =
        request { api.getPendingAreaTicketFulfillment(venueId(), cursor) }

    suspend fun resolveDelivery(code: String): DeliveryResolutionData =
        request {
            api.resolveAreaTicketFulfillment(
                venueId(),
                ScanRequest(code.trim(), "AREA_DELIVERY"),
            )
        }

    suspend fun fulfill(ticketId: String, scannedReceipt: Boolean): AreaTicketFulfillmentResult =
        request {
            api.fulfillAreaTicket(
                venueId(),
                ticketId,
                FulfillAreaTicketRequest(
                    idempotencyKey = UUID.randomUUID().toString(),
                    method = if (scannedReceipt) "RECEIPT_SCAN" else "PAPER_CONFIRMATION",
                ),
            )
        }

    private companion object {
        const val TAG = "AreaTicketRepository"
        const val PLAZO_POR_INTENTO_MS = 5_000L
    }
}

internal fun normalizeAreaTicketPrintReason(reprint: Boolean, reason: String?): String? =
    reason?.trim()?.takeIf { it.isNotEmpty() }
        ?: if (reprint) "Reimpresión solicitada por el operador desde el POS." else null
