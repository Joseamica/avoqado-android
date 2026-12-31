package com.avoqado.pos.cashdrawer.data

import androidx.room.withTransaction
import android.os.Build
import android.util.Log
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventType
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerStatus
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.PasadaConSello
import com.avoqado.pos.core.data.network.conSello
import com.avoqado.pos.core.data.network.selloDeLaPasadaEnCurso
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlin.math.roundToInt
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import com.avoqado.pos.core.data.network.RespuestaProhibida
import com.avoqado.pos.core.data.network.leerCancelable
import com.avoqado.pos.transactions.data.soloDeAvoqado
import okhttp3.Response
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.contentOrNull

private const val TAG = "💰 CashDrawerRepo"

/** El retiro no quedó guardado en el aparato (cola o comprobante): se deshizo y no se mandó nada. */
private const val NO_SE_GUARDO_EL_RETIRO = "No se pudo guardar el retiro en el aparato. Intenta de nuevo."

/** Una entrada de efectivo que no salió en Caja (hz:b258abec:D3). Su mensaje es el que ve la cajera: si repetirla o no. */
class EntradaNoRegistrada(mensaje: String) : IllegalStateException(mensaje)

/** Task 16: la apertura no quedó en la cola del aparato; no se creó la caja local ni se mandó nada. */
const val NO_SE_GUARDO_LA_APERTURA = "No se pudo guardar la apertura. Intenta de nuevo."

/** La apertura no quedó guardada en el aparato ([NO_SE_GUARDO_LA_APERTURA]): no hay caja local ni nada que mandar. */
class AperturaNoGuardada : IllegalStateException(NO_SE_GUARDO_LA_APERTURA)

/** M2: el aparato está en «Ninguna» (no lleva caja): no se abre ninguna. */
class AperturaEnNinguna : IllegalStateException("Este aparato no lleva caja: su efectivo sólo sale en «Cierre del día».")

/** Additive `/cash-drawer/sync` wire contract shared by the producer and its focused test. */
@Serializable
internal data class CashDrawerSyncEventDto(
    val type: String,
    val amount: Double,
    val staffId: String,
    val staffName: String,
    val orderId: String? = null,
    val createdAt: String,
    /** The exact local drawer identity; never replace it with the drawer open at replay time. */
    val sessionId: String,
    /** Stable Room id used by the server's `[venueId, localId]` idempotency key. */
    val localId: String,
)

@Serializable
internal data class CashDrawerSyncEventsRequest(val events: List<CashDrawerSyncEventDto>)

internal fun cashDrawerSyncEventJson(event: CashDrawerEventEntity): String = Json { encodeDefaults = false }.encodeToString(
    CashDrawerSyncEventsRequest.serializer(),
    CashDrawerSyncEventsRequest(
        events = listOf(
            CashDrawerSyncEventDto(
                type = event.type,
                amount = event.amountCents / 100.0,
                staffId = event.staffId,
                staffName = event.staffName,
                orderId = event.orderId,
                createdAt = java.time.Instant.ofEpochMilli(event.createdAt).toString(),
                sessionId = event.sessionId,
                localId = event.id,
            ),
        ),
    ),
)

// MARK: - API Request/Response Models

/**
 * El cuerpo de `POST /cash-drawer/open`. `localId` y `openedAt` son ADITIVOS (Task 8b N1, 5-sep-2026):
 * la LLAVE de la cola —la misma con la que el servidor ya deduplica `pay-in`/`pay-out`— y la hora REAL
 * (ISO-8601) a la que la caja se abrió EN EL APARATO. Sin ellos el servidor estampaba la hora del
 * REPLAY (medido en la Samsung: abierta 10:22, registrada 10:31) y no podía reconocer un reintento:
 * devolvía `cajaCreada:false` sobre la PROPIA caja del cajero. Un servidor anterior a N1 los ignora, y
 * `encodeDefaults = false` no manda los nulos: una cola legada sin llave viaja como antes.
 */
@Serializable
private data class OpenDrawerRequest(
    val startingAmount: Double,
    val deviceName: String? = null,
    val localId: String? = null,
    val openedAt: String? = null,
    /**
     * Varias cajas (hz:de3ca3e4:D1): la caja que se abre. La principal NO lo manda (null + `encodeDefaults = false`), nunca "": un
     * SERVIDOR sin varias cajas no lo conoce y abre la principal, como siempre.
     */
    val cajaId: String? = null,
    /** hz:45c542ef:D4: quién la abrió en el aparato y su firma, como en [PayInRequest]. */
    val staffId: String? = null,
    val firmaDelAutor: String? = null,
)

/**
 * 🔴 `localId` es la LLAVE DE IDEMPOTENCIA del movimiento, y es el mismo id con el
 * que la fila vive en Room. Sin ella, la fila que crea el server nace anónima y
 * **ninguna** versión futura del cliente puede reconocerla como suya: el eco del sync
 * entra como fila nueva y el mismo ingreso/retiro se cuenta dos veces, para siempre.
 * Ése era el agujero — la fusión por llave estaba escrita en el cliente pero la
 * tubería llegaba seca, porque `payIn`/`payOut` del server creaban el evento sin
 * `localId` (nadie se lo mandaba).
 *
 * El valor NUNCA se regenera: si cambiara entre dos reintentos del mismo movimiento
 * dejaría de ser una llave y el server insertaría dos filas en vez de deduplicar
 * contra `@@unique([venueId, localId])`. Es el mismo contrato que ya usa el push de
 * ventas (`SyncEventDto.localId`) y el outbox de intents.
 *
 * Aditivo a propósito: un server viejo que no conozca el campo simplemente lo ignora
 * y todo se comporta como hoy. Mandar la llave nunca puede impedir registrar dinero.
 */
@Serializable
private data class PayInRequest(
    val amount: Double,
    val note: String? = null,
    val localId: String,
    val sessionId: String? = null,
    /** Encargo 921513: la hora REAL del movimiento (ISO-8601), sólo del reenvío de la cola. Nula no viaja; un SERVIDOR viejo la ignora. */
    val createdAt: String? = null,
    /** Encargo 921513 (Codex r2): cuánto esperó en la cola, con el reloj del aparato. El SERVIDOR calcula «llegada − espera». */
    val edadMs: Long? = null,
    /** hz:nube0000:na7ab987: quién lo hizo en el aparato ([autorParaElServidor]). Nulo no viaja; un SERVIDOR viejo lo ignora. */
    val staffId: String? = null,
    /** hz:45c542ef:D4: [PendingDrawerOp.firma]. */
    val firmaDelAutor: String? = null,
)

@Serializable
private data class PayOutRequest(
    val amount: Double,
    val note: String? = null,
    val localId: String,
    val sessionId: String? = null,
    /** Encargo 921513: la hora REAL del movimiento (ISO-8601), sólo del reenvío de la cola. Nula no viaja; un SERVIDOR viejo la ignora. */
    val createdAt: String? = null,
    /** Encargo 921513 (Codex r2): cuánto esperó en la cola, con el reloj del aparato. El SERVIDOR calcula «llegada − espera». */
    val edadMs: Long? = null,
    /** hz:nube0000:na7ab987: quién lo hizo en el aparato ([autorParaElServidor]). Nulo no viaja; un SERVIDOR viejo lo ignora. */
    val staffId: String? = null,
    /** hz:45c542ef:D4: [PendingDrawerOp.firma]. */
    val firmaDelAutor: String? = null,
)

/**
 * hz:nube0000:na7ab987: el autor de un ingreso o retiro tal como lo espera el SERVIDOR (`staffId`, opcional, texto ≤ 64). Vacío o
 * demasiado largo no viaja (sería inválido): queda «como hoy», a nombre de quien sube. El SERVIDOR decide si acepta al autor.
 */
internal fun autorParaElServidor(autor: String?): String? = autor?.takeIf { it.isNotBlank() && it.length <= 64 }

/** La hora de un ingreso o retiro de la cola para el SERVIDOR: cuándo se hizo (ISO-8601) y cuánto lleva esperando. */
data class HoraDelMovimiento(val createdAt: String?, val edadMs: Long?)

/** El instante de un movimiento en el reloj que no se mueve a mano: el arranque del aparato y su `elapsedRealtime`. */
data class InstanteMonotonico(val arranque: String, val ms: Long)

/** Antes de esto no hay movimientos reales: una cola legada trae `at = 1` y esa hora no se manda (quedaría en la apertura). */
private const val HORA_MINIMA_CREIBLE_MS = 1_577_836_800_000L // 2020-01-01T00:00:00Z

/**
 * Encargo 921513 (founder 16-nov «A»): la hora REAL de un ingreso o retiro que se REENVÍA desde la cola: su hora de pared [at] (ISO)
 * y cuánto esperó, medido con el reloj MONOTÓNICO ([entonces] → [ahora]), que no cambia aunque alguien mueva el reloj de pared
 * durante la espera (Codex r2 #1 y r3 #1: una resta de dos horas de pared no prueba tiempo transcurrido). El SERVIDOR guarda
 * «llegada − espera», que además cancela un reloj de pared desfasado. Si el aparato se reinició mientras esperaba (otro arranque), o la
 * operación es de una versión anterior (sin instante), sólo viaja la hora de pared. `null` sólo para una cola legada sin hora creíble.
 * El SERVIDOR la acota a la vida de la caja.
 */
fun horaDelMovimientoParaElServidor(at: Long, entonces: InstanteMonotonico?, ahora: InstanteMonotonico): HoraDelMovimiento? {
    // Codex r4 #3: el arranque de respaldo (`t<minuto>`, cuando no se pudo leer el boot_id) sale de la hora de pared y dos arranques
    // pueden compartirlo: con él no se acredita una espera. Un boot_id real es hexadecimal y nunca empieza con «t».
    val espera = entonces
        ?.takeIf { it.arranque == ahora.arranque && !it.arranque.startsWith("t") }
        ?.let { ahora.ms - it.ms }
        ?.takeIf { it >= 0 }
    // Codex r4 #1: una hora de pared imposible (antes de 2020) no viaja, pero una espera medida sí: el SERVIDOR usa «llegada − espera».
    val hora = at.takeIf { it >= HORA_MINIMA_CREIBLE_MS }?.let { java.time.Instant.ofEpochMilli(it).toString() }
    return if (hora == null && espera == null) null else HoraDelMovimiento(hora, espera)
}

/** El instante monotónico de ESTE momento (arranque + `elapsedRealtime`). */
internal fun instanteMonotonicoAhora(): InstanteMonotonico =
    InstanteMonotonico(com.avoqado.pos.core.data.lan.DuenoDeCuentas.ARRANQUE, android.os.SystemClock.elapsedRealtime())

@Serializable
/**
 * [localId] = la llave del cierre (el id de su evento CLOSE local; hz:de3ca3e4:D1, 4-dic). Con ella el SERVIDOR dice quién cerró
 * la caja: 200 si es este mismo cierre (también el reintento de una respuesta perdida), 409 `CAJA_YA_CERRADA` si la cerró otro.
 */
private data class CloseDrawerRequest(
    val actualAmount: Double, val note: String? = null, val sessionId: String? = null, val localId: String? = null,
    /** hz:45c542ef:D4: quién contó y cerró en el aparato y su firma, como en [PayInRequest]. */
    val staffId: String? = null, val firmaDelAutor: String? = null,
)

/**
 * Qué hacer con un INGRESO, un RETIRO o un CIERRE de la cola, según lo que contestó el servidor.
 *
 * 🔴 Una APERTURA no pasa por aquí: su contrato es distinto y vive en [clasificarApertura].
 * Mezclarlas fue el defecto C2 — el 409 de una apertura significa «ya hay un turno abierto», que
 * NO es un rechazo, mientras que en un retiro sí lo es.
 *
 * [YA_CERRADA] sólo sale de un CIERRE (hz:de3ca3e4:D1): 409 `CAJA_YA_CERRADA` (la cerró otro aparato, el panel o el cierre
 * automático) o 404 (la caja no existe en la sucursal). No es un cierre bueno —este conteo no quedó en el servidor— ni se
 * reintenta: sale de la cola y la caja queda cerrada aquí sin firmar ([CashDrawerRepository.laCerroOtroAparato]).
 */
internal enum class DestinoDeLaOperacion { CONFIRMADA, REINTENTAR, RECHAZADA, YA_CERRADA }

/** La nota de una caja que este aparato ve cerrada pero cuyo cierre firmó OTRO aparato (D9 y [DestinoDeLaOperacion.YA_CERRADA]). */
internal const val NOTA_CERRADA_EN_OTRO_APARATO = "Cerrada en otro aparato"

/** La nota de una caja abierta sin red que se archiva al pasarse a la que el negocio ya tenía abierta. Sale en el Historial. */
internal const val NOTA_YA_HABIA_OTRA_CAJA = "El negocio ya tenía otra caja abierta"

/**
 * Una caja que este aparato contó y quiso cerrar, pero que ya había cerrado OTRO aparato (hz:de3ca3e4:D1). Vive en
 * `SecureStorage`, no en Room: el historial reescribe la fila de la caja con el corte del otro aparato. [visto] = el cajero ya
 * vio «Tu conteo no se guardó». [sola] = la cerró el cierre automático del SERVIDOR, no otro aparato. Sólo nace de un 409 o un 404
 * del SERVIDOR al cierre, nunca de que una fila diga CLOSED (Codex t14 r2 #6).
 */
@Serializable
internal data class CajaYaCerrada(val sessionId: String, val en: Long, val visto: Boolean = false, val sola: Boolean = false)

/** La nota de una caja que el SERVIDOR cerró solo (cierre automático) antes de que llegara el cierre de este aparato. */
internal const val NOTA_SE_CERRO_SOLA = "Se cerró sola"

/** Cuántas marcas se conservan por sucursal (las más recientes). */
private const val TOPE_DE_CAJAS_YA_CERRADAS = 50

/**
 * Lo que pasó al cerrar la caja contada. [laCerroOtroAparato] = otro aparato ya la había cerrado (el servidor lo dijo al
 * reproducir este cierre, o el sondeo lo supo antes): este conteo NO se guardó.
 */
data class CierreDeLaCaja(val caja: CashDrawerSessionEntity, val laCerroOtroAparato: Boolean)

/**
 * 🔴 D7 (hz:ddfcd1d0:D7; founder, 2-dic: «A», 15 s): tope de cada LECTURA de la caja al servidor (caja abierta, historial y
 * desglose por forma de pago). Con el WiFi bien y el SERVIDOR colgado, OkHttp esperaba sus 30 s en cada una y el corte parcial
 * tardaba ~90 s en salir. Con 15 s, del toque al papel son ≈33 s como mucho (15 la caja abierta, 15 el desglose y los 3 de los
 * vales) y el ticket sale marcado «sin confirmar». 15 s y no menos: una lectura de un servidor SANO con la sesión vencida y red
 * de 3 s (401, renovar, reintentar) tarda ≈9–12 s y tiene que llegar (Codex r3 #4).
 * Es el plazo TOTAL de la llamada (conectar, enviar, leer y los reintentos de OkHttp), no el de cada lectura del socket. El DNS
 * no lo corta (límite de OkHttp, también hoy).
 * Los ENVÍOS (abrir, cerrar) conservan los 30 s del cliente: cortarlos más seguido sólo multiplica las dudas. El retiro no: su duda la
 * resuelve la cola con su llave, y la cajera espera enfrente ([CashDrawerRepository.topeDelRetiroMs], hz:ae1ef5f1:D1).
 */
internal const val TOPE_DE_LECTURA_DE_LA_CAJA_S = 15L

/** hz:054be7fb:D1: con Caja a la vista, cada cuánto se baja el historial entero aunque nada parezca haber cambiado. */
private const val CADA_CUANTO_EL_HISTORIAL_ENTERO_MS = 10 * 60_000L

/** Una LECTURA de la caja con su tope ([TOPE_DE_LECTURA_DE_LA_CAJA_S]). Bloquea: llámala dentro de `Dispatchers.IO`. */
internal fun OkHttpClient.leerConTope(request: Request): Response =
    newCall(request).apply { timeout().timeout(TOPE_DE_LECTURA_DE_LA_CAJA_S, TimeUnit.SECONDS) }.execute()

/**
 * Task 16: tope de la lectura de «lo cobrado antes de abrir» para la hoja «Abrir caja». La hoja sale AL MOMENTO y la línea llega
 * después; si el SERVIDOR no contesta en este tiempo, la hoja va sin línea (vc-r4 #4).
 */
internal const val TOPE_ANTES_DE_ABRIR_S = 4L

/** `?caja=` de `/current` para la «Caja principal» (varias cajas, hz:de3ca3e4:D1): en Room y en el API la principal es null. */
internal const val CAJA_PRINCIPAL = "PRINCIPAL"

/** Ya hay un turno de caja abierto en el negocio. Sobre una APERTURA significa «adopta el mío». */
internal const val CODIGO_CAJA_YA_ABIERTA = "CASH_SHIFT_ALREADY_OPEN"

/** El servidor está cerrando el turno anterior. TRANSITORIO: milisegundos, se reintenta. */
internal const val CODIGO_CIERRE_EN_PROCESO = "SHIFT_CLOSE_IN_PROGRESS"

/** 409 de un CIERRE con llave: la caja ya la había cerrado otro aparato, el panel o el cierre automático (hz:de3ca3e4:D1). */
internal const val CODIGO_CAJA_YA_CERRADA = "CAJA_YA_CERRADA"

/**
 * El `code` de negocio que el servidor pone en el cuerpo del error (`{message, code}`), o `null`
 * si no lo trae. PURA y tolerante: un cuerpo vacío, HTML de un proxy o JSON roto devuelven `null`
 * y la clasificación cae al comportamiento por código HTTP de siempre.
 *
 * 🔴 Se lee la LLAVE `code`, nunca se busca el texto dentro del mensaje. Un motivo que mencionara
 * «ya hay un turno abierto» en prosa no puede cambiar el destino de una operación de dinero —
 * es la misma trampa del `texto.contains("400")` que ya costó un retiro borrado.
 */
/** Varias cajas: `GET /current?caja=` o el `POST /open` de una caja que no existe (o es de otra sucursal) en el negocio. */
internal const val CODIGO_CAJA_NO_EXISTE = "CAJA_NO_EXISTE"

internal fun codigoDeNegocio(cuerpo: String): String? = try {
    Json { ignoreUnknownKeys = true }.parseToJsonElement(cuerpo)
        .jsonObject["code"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
} catch (_: Exception) {
    null
}

/**
 * 🔴 Función PURA a propósito: es la única forma de probar un 429 o un 503 sin un servidor
 * que los produzca. Antes esta decisión vivía dentro de la llamada de red y nadie la ejercitaba.
 *
 * Tres desenlaces, no dos. Un booleano "¿se quita de la cola?" mezclaría el caso en que el
 * servidor YA TIENE la operación con el caso en que la rechazó — y el segundo es dinero que
 * hay que enseñarle al cajero, no basura que se tira.
 *
 * `code = 0` significa que la llamada ni siquiera salió (sin red).
 */
/**
 * 🔴 Los ÚNICOS 4xx que significan "esto nunca va a funcionar".
 *
 * La lista es EXPLÍCITA, no un rango. Un rango `400..499` arrastra códigos que son transitorios
 * —el **401** de un token vencido, sobre todo: tras reautenticarse el movimiento sí habría
 * entrado— y descartarlos borra dinero para siempre (Codex, 4ª auditoría). Ante un 4xx que no
 * conocemos se REINTENTA: quedarse atorado es ruidoso y se puede arreglar; perder un retiro es
 * silencioso y no.
 */
private val RECHAZOS_DEFINITIVOS = setOf(400, 403, 409, 422)

/**
 * @param codigoDelServidor el `code` del cuerpo (ver [codigoDeNegocio]). 🔴 **Un 409 significa
 * cosas OPUESTAS según ese código**, y tratarlos igual cuesta dinero en las dos direcciones:
 * `SHIFT_CLOSE_IN_PROGRESS` dura milisegundos y descartarlo pierde la intención de abrir la
 * caja para siempre; `CASH_SHIFT_ALREADY_OPEN` sobre una apertura quiere decir que el turno YA
 * está abierto —normalmente porque mi propio POST sí llegó y la respuesta se perdió— y marcarlo
 * como rechazo dejaría al cajero con un aviso rojo por una caja que está perfectamente abierta.
 */
internal fun clasificarRespuestaDelServer(
    kind: String,
    code: Int,
    codigoDelServidor: String? = null,
): DestinoDeLaOperacion = when {
    code in 200..299 -> DestinoDeLaOperacion.CONFIRMADA
    // El código de negocio se lee ANTES del 409 genérico, que si no se lo tragaría.
    code == 409 && codigoDelServidor == CODIGO_CIERRE_EN_PROCESO -> DestinoDeLaOperacion.REINTENTAR
    code == 409 && kind == "CLOSE" && codigoDelServidor == CODIGO_CAJA_YA_CERRADA -> DestinoDeLaOperacion.YA_CERRADA
    // El 404 dice lo contrario según la operación: para un CIERRE es "esa caja ya no está abierta" y se da por hecho, igual que
    // en develop; para un movimiento es "aún no conozco esa caja", y descartarlo borraría un retiro real.
    // 🔴 hz:de3ca3e4:D1, orden de publicación: el 404 NO es YA_CERRADA aunque el cierre lleve llave. Si esta app sale antes que el
    // SERVIDOR nuevo, el reintento de una respuesta perdida recibe 404 del servidor viejo y diría «la cerró otro aparato» en falso.
    // Sólo el 409 `CAJA_YA_CERRADA` pone la marca.
    code == 404 -> if (kind == "CLOSE") DestinoDeLaOperacion.CONFIRMADA else DestinoDeLaOperacion.REINTENTAR
    code in RECHAZOS_DEFINITIVOS -> DestinoDeLaOperacion.RECHAZADA
    // Todo lo demás se reintenta: sin red (0), 5xx, 408 y 429 ("vas muy rápido" / "se agotó el
    // tiempo"), 401 (token vencido) y cualquier 4xx que no esté en la lista de arriba.
    else -> DestinoDeLaOperacion.REINTENTAR
}

/**
 * 🔴 EL CONTRATO REAL DE `POST /cash-drawer/open`, MEDIDO EN LAS DOS RAMAS DEL SERVIDOR (4-sep).
 *
 * La versión anterior de esta tarea se construyó sobre dos premisas FALSAS y por eso el camino
 * que de verdad corre no tenía ni una prueba:
 *
 * | Servidor | Ya hay una caja abierta | Respuesta |
 * |---|---|---|
 * | `develop` (el que se despliega con estas apps) | no | **201** con `cajaCreada: true` |
 * | `develop` | **sí** | **201 con la caja EXISTENTE** y `cajaCreada: false` — el servidor LIGA, no rebota |
 * | `develop` | carrera de dos aperturas | 409 `CASH_SHIFT_ALREADY_OPEN` |
 * | `develop` | cierre de turno en curso | 409 `SHIFT_CLOSE_IN_PROGRESS` (transitorio) |
 * | `main` (producción HOY) | sí | **409 SIN `code`** |
 * | `main` | no | 201 **sin** `cajaCreada` (campo ausente) |
 *
 * De ahí los cinco desenlaces:
 *  - [CREADA] 201 con `cajaCreada: true` **o el campo ausente**: mi apertura creó la caja.
 *  - [LIGADA] 201 con `cajaCreada: false`: el servidor me ligó a una caja que YA estaba. No es
 *    «abriste»: es adoptar la de alguien más, y eso se le DICE al cajero (su fondo no se registró).
 *  - [PREGUNTAR_POR_LA_SUYA] cualquier 409 que no sea el transitorio — **con código o sin él**,
 *    porque producción no manda ninguno: se consulta `GET /current` y se adopta lo que conteste.
 *  - [REINTENTAR] sin red, 5xx, 401, 404, 408, 429 y el 409 `SHIFT_CLOSE_IN_PROGRESS`.
 *  - [RECHAZADA] 400 / 403 / 422: el servidor nunca la va a aceptar. **La apertura NO se borra.**
 */
internal enum class DesenlaceDeLaApertura { CREADA, LIGADA, PREGUNTAR_POR_LA_SUYA, REINTENTAR, RECHAZADA }

/** Los ÚNICOS códigos con los que una APERTURA no va a funcionar nunca. El 409 NO está: liga o pregunta. */
private val RECHAZOS_DE_APERTURA = setOf(400, 403, 422)

/**
 * 🔴 Función PURA: es la única forma de probar fila por fila la tabla de arriba sin un servidor
 * que la produzca.
 *
 * @param cajaCreada lo que dijo el cuerpo (ver [leerCajaCreada]). `null` = el campo no venía, que
 * es lo que contesta producción hoy y significa CREADA: ese servidor rebota con 409 cuando ya hay
 * una caja, así que un 201 suyo sólo puede ser una caja nueva.
 */
internal fun clasificarApertura(
    code: Int,
    codigoDelServidor: String? = null,
    cajaCreada: Boolean? = null,
): DesenlaceDeLaApertura = when {
    code in 200..299 -> if (cajaCreada == false) DesenlaceDeLaApertura.LIGADA else DesenlaceDeLaApertura.CREADA
    // Transitorio: dura milisegundos. Descartarlo perdería la intención de abrir para siempre.
    code == 409 && codigoDelServidor == CODIGO_CIERRE_EN_PROCESO -> DesenlaceDeLaApertura.REINTENTAR
    // 🔴 CUALQUIER otro 409, con código o SIN él. Producción (`main`) contesta 409 pelón y la
    // versión anterior lo leía como RECHAZO: bloqueaba la caja de por vida por una respuesta
    // que sólo quiere decir «ya hay un turno abierto, adopta el mío».
    code == 409 -> DesenlaceDeLaApertura.PREGUNTAR_POR_LA_SUYA
    code in RECHAZOS_DE_APERTURA -> DesenlaceDeLaApertura.RECHAZADA
    // Varias cajas: la caja de esta apertura ya no existe en el negocio. Nunca va a existir: rechazo final (visible, no frena la cola).
    // M4: el `POST /open` contesta 400 `CAJA_NO_EXISTE` (ya cae arriba, en RECHAZOS_DE_APERTURA); este 404 con el código es el de la
    // recuperación (`GET /current?caja=`), por si alguna vez llega por aquí.
    code == 404 && codigoDelServidor == CODIGO_CAJA_NO_EXISTE -> DesenlaceDeLaApertura.RECHAZADA
    // 404 incluido: el servidor todavía no conoce nada de esta caja.
    else -> DesenlaceDeLaApertura.REINTENTAR
}

/**
 * Cómo terminó UN intento contra el servidor, visto desde la única pregunta que le importa al
 * tope de la barrera y al backoff: **¿el servidor se enteró?**
 *
 * 🔴 Existe porque preguntárselo a una bandera global era MENTIRA en este aparato (R2-P2-1, la
 * re-revisión del 5-sep-2026). `ConnectivityMonitor.isFullyConnected` incluye `isServerReachable`,
 * y esa la escribe el [com.avoqado.pos.core.data.network.ConnectivityInterceptor] montado en el
 * MISMO `OkHttpClient` que hace el `POST /open`: ante un 5xx o un `IOException` llama a
 * `reportServerError()` **dentro** del `execute()`. O sea que el propio intento apagaba la bandera
 * milisegundos antes de que se la consultara, y con el servidor 500eando el reloj del tope no
 * arrancaba NUNCA — los cobros del día se quedaban en la tablet. Y la prueba que lo cubría pasaba
 * porque su `OkHttpClient` falso no lleva el interceptor: un estado que el aparato no produce.
 */
internal sealed interface DesenlaceDelIntento {
    /** Hubo respuesta HTTP. El código da igual: un 500 demuestra que el servidor contestó. */
    data class Respondio(val code: Int) : DesenlaceDelIntento

    /** No hubo respuesta; sólo queda la excepción que lo impidió. */
    data class Fallo(val error: Throwable) : DesenlaceDelIntento
}

/**
 * Los fallos que demuestran que el paquete NUNCA salió del aparato, por MENSAJE. Se miran además
 * de los tipos porque «Network is unreachable» viaja a veces dentro de un `SocketException` pelón.
 */
private val MARCAS_DE_SIN_RUTA = listOf(
    "unable to resolve host",
    "network is unreachable",
    "no route to host",
    "no address associated with hostname",
)

/**
 * 🔴 Función PURA: ¿este intento LLEGÓ a la red? Es lo único que decide si arranca el reloj del
 * tope ([TOPE_DE_LA_BARRERA_MS]) y si aplica el backoff ([BACKOFF_DE_LA_APERTURA_MS]).
 *
 * La regla, y se decide por el DESENLACE del propio intento, jamás preguntándole a un monitor que
 * ese intento acaba de mutar:
 *
 * | Desenlace | ¿Llegó? | Por qué |
 * |---|---|---|
 * | Respuesta HTTP, **cualquier código** (500 incluido) | **sí** | si contestó, se enteró |
 * | `SocketTimeoutException` | **sí** | hubo ruta y algo al otro lado nos hizo esperar 30 s |
 * | `UnknownHostException` | no | ni siquiera resolvió el nombre: el DNS es lo primero que muere sin WiFi |
 * | `ConnectException` | no | el sistema supo al instante que no había a dónde ir |
 * | mensaje con «unreachable» / «no route to host» | no | lo mismo, por otra puerta |
 * | cualquier otra excepción | **sí** | ver abajo |
 *
 * 🔴 **Por qué lo desconocido cuenta como «sí».** El coste es asimétrico y va en direcciones
 * distintas: clasificar de más suelta los cobros a la media hora y eso se VE («Cobros enviados sin
 * caja», y el dashboard los muestra fuera de turno); clasificar de menos deja el dinero del día
 * dentro de la tablet para siempre y en silencio. Además el caso «no hay red» ya está cubierto dos
 * veces —el pre-chequeo del monitor antes de intentar y los tipos de arriba, que son los que
 * Android lanza de verdad con el WiFi apagado—, así que una excepción desconocida DESPUÉS de que
 * el aparato dijera tener red es casi siempre una conversación real con el servidor.
 *
 * ⚠️ DECLARADO: un timeout de CONEXIÓN también es `SocketTimeoutException` en OkHttp, así que
 * cuenta como «llegó». Distinguirlo exigiría leer el TEXTO del mensaje («failed to connect»), que
 * es justo la clase de llave frágil que este repo ya pagó cara; y treinta segundos de espera no es
 * la firma de un WiFi apagado — ésa falla al instante, por DNS.
 */
internal fun intentoLlegoALaRed(desenlace: DesenlaceDelIntento): Boolean = when (desenlace) {
    is DesenlaceDelIntento.Respondio -> true
    is DesenlaceDelIntento.Fallo -> cadenaDeCausas(desenlace.error).none(::esFalloSinRuta)
}

/** La excepción y sus causas, sin ciclos (una causa que se apunte a sí misma colgaría el bucle). */
private fun cadenaDeCausas(error: Throwable): List<Throwable> {
    val vistos = mutableListOf<Throwable>()
    var actual: Throwable? = error
    while (actual != null && vistos.none { it === actual } && vistos.size < 16) {
        vistos += actual
        actual = actual.cause
    }
    return vistos
}

private fun esFalloSinRuta(e: Throwable): Boolean = when {
    // 🔴 Antes que nada: `SocketTimeoutException` NO hereda de `ConnectException`, pero dejarlo
    // explícito impide que un futuro «if es IOException» se lo lleve por delante.
    e is SocketTimeoutException -> false
    // D80: la frenó el sello antes de salir (entró otra persona): el servidor ni se enteró.
    e is com.avoqado.pos.core.data.network.SesionCambiada -> true
    e is UnknownHostException || e is ConnectException -> true
    else -> MARCAS_DE_SIN_RUTA.any { it in e.message?.lowercase().orEmpty() }
}

/**
 * `data.cajaCreada` del cuerpo de `POST /open`, o `null` si no viene / no se puede leer.
 *
 * 🔴 Se lee la LLAVE, nunca el texto. Y `null` NO es `false`: un servidor viejo que no manda el
 * campo abrió una caja nueva (rebota con 409 si ya había una), así que confundirlos le sacaría al
 * cajero un aviso de «adopté la caja de otro» en cada apertura normal contra producción.
 */
internal fun leerCajaCreada(cuerpo: String): Boolean? = try {
    val root = Json { ignoreUnknownKeys = true }.parseToJsonElement(cuerpo).jsonObject
    val obj = (root["data"] as? JsonObject) ?: root
    obj["cajaCreada"]?.jsonPrimitive?.booleanOrNull
} catch (_: Exception) {
    null
}

/**
 * La LLAVE de la apertura de la caja que el servidor devuelve (Task 8b N1): `data.localId`, el echo
 * de la `localId` con la que quedó guardado su evento OPEN. Si el echo no viene, se busca en el
 * evento OPEN de `data.events` (es la misma llave: `formatEvent` la manda por evento, y así también
 * sirve para `GET /current`). `null` = servidor anterior a N1 o caja abierta por una app sin llave:
 * [esMiPropiaCaja] cae entonces a la regla heurística de siempre.
 */
internal fun leerLlaveDeLaApertura(cuerpo: String): String? = try {
    val root = Json { ignoreUnknownKeys = true }.parseToJsonElement(cuerpo).jsonObject
    val obj = (root["data"] as? JsonObject) ?: root
    obj["localId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: llaveDelEventoOpen((obj["events"] ?: root["events"]) as? JsonArray)
} catch (_: Exception) {
    null
}

/** La `localId` del evento OPEN de una lista de eventos del servidor, o `null` si no hay o no trae llave. */
internal fun llaveDelEventoOpen(events: JsonArray?): String? = events
    ?.mapNotNull { it as? JsonObject }
    ?.firstOrNull { it["type"]?.jsonPrimitive?.contentOrNull == CashDrawerEventType.OPEN.name }
    ?.get("localId")?.jsonPrimitive?.contentOrNull
    ?.takeIf { it.isNotBlank() }

/** Pesos con dos decimales para un texto que lee una persona. Espejo de `formatCurrency`. */
internal fun pesosDeCentavos(cents: Int): String = "$" + String.format(java.util.Locale.US, "%,.2f", cents / 100.0)

/**
 * 🔴 ADOPTAR LA CAJA DE OTRO NUNCA ES SILENCIOSO (hallazgo I1).
 *
 * El servidor liga en vez de rebotar, y **el fondo de lo que ya estaba NUNCA se pisa**: el cajero
 * que contó $2,000 se queda operando sobre una caja de $500 y sólo se entera al cerrar, como un
 * sobrante de $1,500 sin explicación. La regla del proyecto es explícita: lo tardío no se descarta
 * en silencio.
 *
 * Función PURA para que el texto sea IDÉNTICO en Android y en iOS y se pueda probar sin pantalla.
 */
internal fun textoDeAdopcion(quien: String, hora: String, fondoServidorCents: Int, fondoLocalCents: Int): String =
    if (fondoServidorCents == fondoLocalCents) {
        "Se adoptó la caja abierta por $quien."
    } else {
        "Ya había una caja abierta por $quien desde las $hora con fondo ${pesosDeCentavos(fondoServidorCents)}. " +
            "Tu apertura de ${pesosDeCentavos(fondoLocalCents)} no se registró como una caja nueva."
    }

/**
 * La llave a la que se ata la autorización de un retiro. 🔴 IDÉNTICA a `llaveDelRetiro` del SERVIDOR (`src/lib/llaveDelRetiro.ts`,
 * `Math.round(amount * 100)` centavos): si no coinciden, el servidor rechaza un retiro que un gerente sí autorizó.
 */
fun llaveDelRetiro(localId: String, amountCents: Int): String = "pay-out:$localId:$amountCents"

/** Quién tiene la sesión, como firma los movimientos de la caja (y el comprobante del retiro). */
fun nombreDeLaSesion(s: com.avoqado.pos.core.data.local.SecureStorage): String =
    "${s.userFirstName ?: ""} ${s.userLastName ?: ""}".trim().ifEmpty { s.userEmail ?: "Staff" }

/** Cómo terminó [CashDrawerRepository.addPayOut]. */
sealed interface ResultadoDelRetiro {
    /**
     * El retiro quedó guardado en el aparato. [confirmado] = el servidor ya lo tiene; si no, está en la cola (con su
     * autorización) y sube solo. [autorizadoPor] es el nombre que devolvió el servidor, sólo si confirmó.
     */
    data class Hecho(val evento: CashDrawerEventEntity, val autorizadoPor: String?, val confirmado: Boolean) : ResultadoDelRetiro

    /**
     * El servidor lo rechazó al momento (o no se pudo guardar): el retiro no se hizo. Se deshace (fila, cola y comprobante); si el
     * aparato no alcanza a deshacerlo todo, la operación queda MARCADA como rechazada en la cola (se ve en Caja y su papel no sale).
     */
    data class Rechazado(val mensaje: String) : ResultadoDelRetiro
}

/**
 * Una operación del cajón que este aparato YA hizo en local y que el server aún no confirmó.
 * `kind` = OPEN | CLOSE | PAY_IN | PAY_OUT. `localId` es la llave idempotente del evento (PAY_*)
 * y, en `OPEN`, el id del evento de apertura local — que desde N1 (5-sep-2026) viaja al servidor como
 * su llave idempotente y vuelve como echo (`data.localId`).
 *
 * 🔴 `OPEN` entró después (Task 8b, 4-sep). Una cola guardada en un aparato de la calle sólo trae
 * CLOSE/PAY_IN/PAY_OUT y se lee EXACTAMENTE igual: no se agregó ningún campo, sólo un valor más
 * de `kind`. Hay prueba de eso.
 */
@Serializable
internal data class PendingDrawerOp(
    val kind: String,
    val sessionId: String,
    val amountCents: Int,
    val note: String? = null,
    val localId: String? = null,
    val at: Long,
    /**
     * 🔴 Un rechazo definitivo NO borra la operación: la marca. Sigue siendo dinero que el
     * servidor no tiene, y el cajero tiene que enterarse antes de cerrar su caja. Nulo = viva.
     */
    val rechazadaEn: Long? = null,
    val motivoDelRechazo: String? = null,
    /**
     * 🔴 Cuándo se intentó mandar esto por primera vez **CON RED** sin conseguirlo (P2-4, y su
     * corrección en la ronda 2).
     *
     * Sólo lo escribe la APERTURA, y sirve para una cosa: medir cuánto llevan los cobros
     * esperándola. Vive en disco —no en memoria— porque la espera tiene que sobrevivir a que el
     * cajero mate la app, que es justo lo que pasa en un mostrador.
     *
     * 🔴 «CON RED» es literal y es lo que arregló la ronda 2: un fallo de red devuelve el mismo
     * `Reintentar` que un 5xx, así que abrir la caja con el WiFi apagado fechaba esto milisegundos
     * después y el presupuesto de media hora se consumía **offline** — justo en el local con mala
     * red que el tope decía proteger.
     *
     * 🔴 Y quién contesta «¿hubo red?» cambió en la ronda 3, porque la respuesta anterior era
     * falsa en el aparato: lo decide [intentoLlegoALaRed] sobre el DESENLACE del propio intento
     * (respuesta HTTP —500 incluido— o timeout de socket ⇒ sí; `UnknownHost`/`ConnectException` ⇒
     * no), más el pre-chequeo de que el aparato tuviera red al empezar. Preguntarle a
     * `isFullyConnected` DESPUÉS del intento no servía: el `ConnectivityInterceptor` la apaga
     * dentro de ese mismo POST ante cualquier 5xx, así que con el servidor caído esto se quedaba
     * en `null` para siempre y los cobros del día no salían nunca (R2-P2-1).
     *
     * Nulo = todavía no se ha intentado CON RED, o ya se confirmó. Campo con default: una cola
     * guardada por una versión anterior se lee igual (hay prueba).
     */
    val primerReintentoEn: Long? = null,
    /**
     * 🔴 El ÚLTIMO intento fallido **CON RED** de esta apertura (N-P3-4, ronda 2).
     *
     * Sirve para el backoff, no para el tope: desde que el outbox de mesas también dispara el
     * replay del cajón, cada intent encolado producía otro `POST /open` mientras la apertura
     * estuviera atorada — un POST por artículo agregado a una mesa. Con esto, la apertura no se
     * vuelve a mandar hasta que pasen [BACKOFF_DE_LA_APERTURA_MS].
     *
     * 🔴 También se fecha SÓLO cuando el intento LLEGÓ al servidor, y no es un detalle: un fallo
     * sin ruta nunca lo tocó, así que no hay nada de lo que hacer backoff — y aplicarlo igual
     * retrasaría hasta medio minuto la apertura en el momento que más importa, el instante en que
     * vuelve el WiFi. Esa es la única diferencia frente a la letra del fallo, y está aquí escrita
     * a propósito. Mismo juez que el tope: [intentoLlegoALaRed] sobre el desenlace del intento.
     */
    val ultimoReintentoEn: Long? = null,
    /**
     * 🔴 Sólo para un CIERRE: cuántas sincronizaciones lo retuvieron porque su caja todavía tenía cobros por subir y, aun así, el
     * servidor CONTESTÓ (efectivo sin red en el turno correcto, 24-oct-2026). Contra éste cuenta el tope ([PASES_DEL_CIERRE]):
     * a la tercera, el cierre sale igual y la venta que llegue tarde queda aparte con aviso en el servidor. Lo suma
     * [solicitarPaseConServidor] y [pasesTrasLaPeticion]; ver ahí qué cuenta y qué no. En disco, con la cola, para que sobreviva a un reinicio. Campo con
     * default: una cola guardada por una versión anterior se lee igual.
     */
    val pasesConServidor: Int = 0,
    /**
     * 🔴 Sólo un `PAY_OUT`: la autorización del gerente atada a ESTE retiro ([llaveDelRetiro]; el servidor la acepta 7 días y
     * sólo para esa llave). Viaja con la operación para que el replay la presente igual que el primer POST: si se cae la red
     * justo después del PIN, el retiro sube después sin pedir otro. Nula = sin autorización (el retiro de siempre). Vive en las
     * preferencias cifradas, como el resto de la cola, y nunca se registra en el log. Campo con default: una cola guardada por
     * una versión anterior se lee igual (hay prueba).
     */
    val autorizacion: String? = null,
    /**
     * Encargo 921513 (Codex r3): el ARRANQUE del aparato (`DuenoDeCuentas.ARRANQUE`, el `boot_id`) y su reloj MONOTÓNICO
     * (`SystemClock.elapsedRealtime`) cuando se hizo el ingreso o retiro. Con ellos, cuánto esperó en la cola no depende de que
     * alguien mueva el reloj de pared mientras espera. Nulos en una cola de una versión anterior (se lee igual).
     */
    val arranque: String? = null,
    val atMonotonico: Long? = null,
    /**
     * hz:nube0000:na7ab987: el `staffId` de quien hizo el ingreso o retiro, leído al tocar y guardado en la MISMA escritura de la
     * operación, antes de la red. Viaja como `staffId` en todos sus envíos: si la pasada que lo sube es de otra persona (cierre
     * automático de la sesión), el SERVIDOR lo registra a nombre de quien lo hizo (si lo puede comprobar). Nulo en una cola de una
     * versión anterior (se lee igual y sube como hoy).
     * hz:45c542ef:D4: también en la apertura y el cierre, y dice además con la sesión de quién salen ([conLaSesionDe]).
     */
    val autor: String? = null,
    /** hz:45c542ef:D4: la prueba de que fue [autor], si entró sin internet y todavía no tenía sesión ([SecureStorage.firmaSinSesion]). */
    val firma: String? = null,
    /**
     * hz:b258abec:D3: una entrada de efectivo encolada cuya fila todavía no está en Caja. Se quita en cuanto la fila queda guardada; si
     * el proceso murió antes, [CashDrawerRepository.reponerEntradasEncoladas] la repone con esta marca, sin adivinar por importe ni hora.
     */
    val sinFila: Boolean = false,
    /**
     * Varias cajas (hz:de3ca3e4:D1), sólo en un `OPEN`: la caja que se abrió, fijada al escribir la operación. La apertura sube y se
     * recupera (`/current?caja=`) con ESTA caja aunque el aparato ya esté en otra. null = la principal; una cola de una versión
     * anterior no lo trae y se lee igual (era la principal).
     */
    val cajaId: String? = null,
)

/**
 * En qué estado está la APERTURA de la caja que se está viendo, frente al servidor.
 *
 * 🔴 Existe porque una caja que sólo vive en el aparato se veía IDÉNTICA a una sana (P2 #4 de la
 * auditoría de apps). La regla del workspace es explícita: sin red es un estado NORMAL y se DICE,
 * nunca en rojo. Aquí no hay red que consultar — lo contesta la COLA, que es la verdad de qué
 * llegó y qué no.
 */
enum class EstadoDeLaApertura {
    /** El servidor ya conoce esta caja (o no hay caja que mirar). */
    CONFIRMADA,

    /** Su `OPEN` sigue en la cola: va en camino o no ha podido llegar. No dice si hay internet: «Por sincronizar» junto a quién la abrió. */
    PENDIENTE,

    /** El servidor la rechazó de plano. De eso ya avisa el aviso ROJO, que además ofrece Reintentar. */
    RECHAZADA,
}

/** Función PURA: el estado visible de la apertura de [sessionId] según la cola. */
internal fun estadoDeAperturaVisible(cola: List<PendingDrawerOp>, sessionId: String?): EstadoDeLaApertura {
    if (sessionId == null) return EstadoDeLaApertura.CONFIRMADA
    val apertura = cola.firstOrNull { it.kind == "OPEN" && it.sessionId == sessionId }
        ?: return EstadoDeLaApertura.CONFIRMADA
    return if (apertura.rechazadaEn != null) EstadoDeLaApertura.RECHAZADA else EstadoDeLaApertura.PENDIENTE
}

/**
 * 🔴 EL CAJÓN ES BARRERA DE LOS COBROS — y el orden NO es cosmético (F1, medido el 5-sep-2026).
 *
 * Medido en una Samsung SM-X133: al volver el WiFi, `PaymentSyncService` reintentaba sus cobros y
 * la cola del cajón NO se reproducía sola. Los cobros en efectivo llegaban al servidor ANTES que el
 * `OPEN`, así que nacían con `shiftId = null` y sin `CASH_SALE` en la caja — y el barrido del
 * servidor no los recupera después, porque el `openedAt` que acaba registrando es la hora del
 * replay y no la real. Un cobro que llega sin caja abierta queda huérfano **para siempre**.
 *
 * Por eso: mientras una APERTURA VIVA siga esperando al servidor, los cobros de ese ciclo esperan
 * al siguiente. Es un ciclo de retraso contra dinero que nadie puede reatribuir.
 *
 * 🔴 Una apertura RECHAZADA (`rechazadaEn != null`) NO es barrera, a propósito: el servidor nunca
 * la va a aceptar por su cuenta, así que bloquear con ella congelaría la cola de cobros **para
 * siempre** — y esa apertura ya grita en rojo en la pantalla de Caja, con su propio «Reintentar».
 * Un cobro mal atribuido se puede investigar; un cobro que nunca se manda no existe en ningún
 * reporte. La barrera vale exactamente lo que dura el defecto que la motivó, ni un caso más.
 *
 * 🔴 Y POR ESO MISMO LA BARRERA TIENE TOPE: ver [TOPE_DE_LA_BARRERA_MS] y [estadoDeLosCobros].
 */
internal fun losCobrosPuedenSalir(cola: List<PendingDrawerOp>, ahora: Long): Boolean =
    estadoDeLosCobros(cola, ahora) != EstadoDeLosCobros.ESPERANDO_LA_APERTURA

/**
 * 🔴 CUÁNTO PUEDEN ESPERAR LOS COBROS A QUE LA APERTURA LLEGUE — media hora, y ni un minuto más.
 *
 * Se mide desde el primer intento fallido **QUE LLEGÓ AL SERVIDOR**
 * ([PendingDrawerOp.primerReintentoEn]), no desde que se encoló: sin red no hay nada que
 * reprochar —el servidor ni se enteró— y contar esa espera gastaría el presupuesto entero durante
 * un apagón de WiFi, que es exactamente el defecto N-P2-1 de la re-revisión del 5-sep-2026.
 *
 * 🔴 «Llegó» lo contesta [intentoLlegoALaRed] sobre el desenlace del intento, NUNCA el monitor de
 * conectividad: ver R2-P2-1 en el KDoc de esa función. Con la versión anterior, un `/open` que
 * contestaba 500 —o que se agotaba por timeout— no arrancaba este reloj JAMÁS, así que las cuatro
 * clases de error que el párrafo de abajo enumera se quedaban sin el tope que dice tener.
 *
 * ⚠️ RESIDUO DECLARADO, porque el comentario no puede prometer más que el código: lo que se guarda
 * es un INSTANTE de arranque, no un cronómetro de tiempo conectado. Una vez que el reloj arrancó
 * con red, sigue corriendo aunque después se caiga el WiFi. Es la letra del fallo del controlador
 * y acota el daño al caso que importaba (abrir la caja sin red y quedarse sin red horas); medir
 * sólo los minutos conectados exigiría acumular tiempo en cada intento, y no se hizo.
 *
 * El porqué del tope (P2-4, revisión independiente del 5-sep-2026): hay clases de error que el
 * diseño trata como transitorias PARA SIEMPRE —un 409 cuyo `/current` viene vacío (decisión I3),
 * un 401, un 429, un timeout—. En ese estado la red está bien, el banner de «sin conexión» NO
 * sale, y el cajero, que está en Cobrar y no en Caja, sólo ve subir un contador. Sin tope, sus
 * ventas del día se quedan en el aparato indefinidamente.
 *
 * La comparación que decide el número: **una venta que NUNCA llega al servidor es peor que una
 * venta sin turno.** La segunda se ve en el dashboard como «fuera de turno» y se reatribuye; la
 * primera no existe en ningún reporte. Media hora es más de lo que dura cualquier bache real de
 * WiFi y menos que un turno.
 *
 * La apertura NO se descarta al levantar la barrera: sigue en la cola y se reintenta igual.
 */
internal const val TOPE_DE_LA_BARRERA_MS = 30L * 60 * 1000

/**
 * 🔴 CADA CUÁNTO SE PUEDE REINTENTAR UNA APERTURA ATORADA — medio minuto (N-P3-4).
 *
 * Desde que el outbox de mesas reproduce el cajón antes de drenar (P2-3), CADA intent encolado
 * dispara un replay: con una apertura atorada, agregar diez artículos a una mesa mandaba diez
 * `POST /open` (más sus `GET /current`) contra un servidor que ya está contestando mal. El
 * backoff no cambia ninguna barrera ni ninguna decisión de dinero — sólo deja de repetir en vano.
 *
 * Se mide desde el último intento **con red** ([PendingDrawerOp.ultimoReintentoEn]): un fallo sin
 * red no tocó al servidor, así que al volver el WiFi la apertura sale de inmediato. Sin esa
 * condición, el caso que esta tarea existe para cerrar —abrir sin red y que la apertura vuele en
 * cuanto vuelva— se retrasaría hasta 30 s.
 */
internal const val BACKOFF_DE_LA_APERTURA_MS = 30L * 1000

/**
 * Función PURA: ¿esta apertura acaba de fallar CON RED, y por tanto toca esperar antes de volver
 * a mandarla? El reloj entra por parámetro.
 */
internal fun aperturaEnBackoff(op: PendingDrawerOp, ahora: Long): Boolean {
    val ultimo = op.ultimoReintentoEn ?: return false
    return ahora - ultimo < backoffDeLaApertura(op)
}

/** hz:fa9f0001:D4: tope de la espera progresiva de una apertura que sigue fallando con red (un 429 que no cede). */
internal const val BACKOFF_MAX_DE_LA_APERTURA_MS = 2L * 60 * 1000

/**
 * hz:fa9f0001:D4 (dirección A, Astra): la espera crece mientras la apertura lleve fallando CON RED: tanto como lleva fallando, entre
 * [BACKOFF_DE_LA_APERTURA_MS] (el primer reintento sigue a los 30 s) y [BACKOFF_MAX_DE_LA_APERTURA_MS]. Sin contador nuevo: lo dicen
 * `primerReintentoEn` y `ultimoReintentoEn`, que sólo fecha un intento que llegó al SERVIDOR.
 */
internal fun backoffDeLaApertura(op: PendingDrawerOp): Long {
    val ultimo = op.ultimoReintentoEn ?: return BACKOFF_DE_LA_APERTURA_MS
    return (ultimo - (op.primerReintentoEn ?: ultimo)).coerceIn(BACKOFF_DE_LA_APERTURA_MS, BACKOFF_MAX_DE_LA_APERTURA_MS)
}

/**
 * Qué está pasando con los cobros que dependen de una apertura que aún no llega al servidor.
 *
 * 🔴 Existe para que la app pueda DECIRLO. La barrera es correcta y es invisible: el cajero ve
 * su contador de pendientes subir y lo lee como «no hay internet», cuando la red está bien y lo
 * que falta es su caja. Un estado que sólo aparece en un `Log.w` no es un estado que el negocio
 * pueda resolver. Ver [textoDeCobrosRetenidos].
 */
enum class EstadoDeLosCobros {
    /** Nadie está esperando: no hay una apertura viva en la cola. */
    LIBRES,

    /** Hay una apertura viva y aún dentro del tope: los cobros esperan al siguiente ciclo. */
    ESPERANDO_LA_APERTURA,

    /** La apertura pasó el tope: los cobros ya salen SIN caja, y eso también se dice. */
    ENVIADOS_SIN_CAJA,
}

/** Función PURA: en qué estado está la espera de los cobros. El reloj entra por parámetro. */
internal fun estadoDeLosCobros(cola: List<PendingDrawerOp>, ahora: Long): EstadoDeLosCobros {
    val aperturas = cola.filter { it.kind == "OPEN" && it.rechazadaEn == null }
    if (aperturas.isEmpty()) return EstadoDeLosCobros.LIBRES
    // 🔴 TODAS, no la primera (N-P3-5). Con `firstOrNull`, una apertura vieja y vencida mandaba
    // sobre la cola entera: el cajero abría una caja NUEVA y sus cobros salían igual sin caja,
    // porque el reloj que decidía era el de la anterior. Basta UNA apertura dentro del plazo para
    // que los cobros esperen — el tope es un permiso de último recurso, no un interruptor que se
    // queda encendido.
    val vencida = { op: PendingDrawerOp ->
        // Nunca se ha intentado CON RED: la espera ni siquiera ha empezado.
        op.primerReintentoEn?.let { ahora - it >= TOPE_DE_LA_BARRERA_MS } ?: false
    }
    return if (aperturas.all(vencida)) {
        EstadoDeLosCobros.ENVIADOS_SIN_CAJA
    } else {
        EstadoDeLosCobros.ESPERANDO_LA_APERTURA
    }
}

/**
 * Lo que la banda de arriba dice, o `null` si no hay nada que decir.
 *
 * 🔴 Ámbar, nunca rojo: esto no es una falla, es el estado normal de un mostrador con WiFi malo
 * — la misma regla que el banner de «sin conexión». Y las dos frases dicen QUÉ pasó con el dinero,
 * que es lo único que el cajero necesita saber para decidir si llama a alguien.
 */
internal fun textoDeCobrosRetenidos(estado: EstadoDeLosCobros): String? = when (estado) {
    EstadoDeLosCobros.LIBRES -> null
    EstadoDeLosCobros.ESPERANDO_LA_APERTURA ->
        "Falta terminar de sincronizar la caja: los cobros que esperan se envían solos"
    EstadoDeLosCobros.ENVIADOS_SIN_CAJA ->
        "Cobros enviados sin caja: la apertura sigue pendiente"
}

// MARK: - Efectivo sin red en el turno correcto (21-oct-2026): la caja de cada cobro

/**
 * 🔴 LA BARRERA DE LA APERTURA, POR CAJA (barrera 1). Las cajas cuya apertura sigue VIVA en la cola y dentro de su tope: un cobro
 * de una de ellas espera; un cobro de una caja que ya está confirmada sale aunque haya otra apertura pendiente después.
 *
 * Antes la barrera era UNA para todos ([estadoDeLosCobros]) y con el cierre esperando a sus cobros (barrera 2) eso cerraba un
 * ciclo: el cierre de A esperaba los cobros de A, que esperaban a la apertura de B, que va detrás del cierre de A (Codex r1 #8).
 * La apertura rechazada no es barrera (como hoy), y la que pasó su tope tampoco: sus cobros salen sin caja, como hoy.
 *
 * Función PURA: el reloj entra por parámetro.
 */
internal fun cajasEsperandoApertura(cola: List<PendingDrawerOp>, ahora: Long): Set<String> =
    cola.asSequence()
        .filter { it.kind == "OPEN" && it.rechazadaEn == null }
        // Nunca intentada CON red: su espera ni siquiera ha empezado (mismo criterio que [estadoDeLosCobros]).
        .filter { op -> op.primerReintentoEn?.let { ahora - it < TOPE_DE_LA_BARRERA_MS } ?: true }
        .map { it.sessionId }
        .toSet()

/** A cuántas sincronizaciones con el servidor contestando sale un cierre aunque su caja tenga cobros por subir. */
internal const val PASES_DEL_CIERRE = 3

/**
 * El espacio mínimo entre dos pases del mismo cierre (reloj monotónico). Mayor que el reintento más largo de un cobro (30 s): entre un
 * pase y el siguiente la cola siempre intentó subir las ventas, y diez cobros seguidos no gastan el tope en segundos.
 */
internal const val ESPACIO_ENTRE_PASES_MS = 5L * 60 * 1000

/** Lo que decide UN intento con el servidor contestando sobre un cierre retenido: si cuenta como pase y desde cuándo se mide el siguiente. */
internal data class PasoDelCierre(val cuenta: Boolean, val intentoEn: Long)

/**
 * Función PURA: el primer intento sólo arma la cuenta; uno a menos de [ESPACIO_ENTRE_PASES_MS] del anterior no cuenta ni la mueve; uno
 * que llega después cuenta y desde él se mide el siguiente. Un reloj que retrocede (otro arranque del sistema) vuelve a armar.
 */
internal fun pasoDelCierre(anterior: Long?, ahora: Long): PasoDelCierre = when {
    anterior == null || ahora < anterior -> PasoDelCierre(cuenta = false, intentoEn = ahora)
    ahora - anterior >= ESPACIO_ENTRE_PASES_MS -> PasoDelCierre(cuenta = true, intentoEn = ahora)
    else -> PasoDelCierre(cuenta = false, intentoEn = anterior)
}

/**
 * 🔴 EL CIERRE ESPERA A SUS COBROS (barrera 2). Con un solo aparato, cerrar la caja sin red y abrir otra mandaba el cierre
 * antes que las ventas que se hicieron en ella: el servidor firmaba un sobrante y las ventas caían en el turno nuevo. Ahora el
 * cierre de la caja X no sale mientras X tenga cobros que suben solos ([PendingCashSales.cajasDeCobrosPorSubir]); el que sólo resuelve
 * una persona no lo detiene (hz:310453f8:D7).
 *
 * Con TOPE: a los [PASES_DEL_CIERRE] pases con el servidor contestando el cierre sale igual. Una venta que llegue después
 * queda aparte con aviso en el servidor, nunca en el turno nuevo. Sin cobros por subir no espera nada.
 *
 * 🔴 Codex apps r1–r4: el tope era TIEMPO con red (media hora) y cada ronda encontró otra forma de contar tiempo sin que las ventas
 * pudieran subir (sin red, servidor caído, app dormida, Windows suspendida, reloj del aparato cambiado). El founder aprobó contarlo
 * en INTENTOS (24-oct): ningún reloj entra aquí. Qué cuenta como pase: [solicitarPaseConServidor] y [pasesTrasLaPeticion].
 *
 * Función PURA.
 */
internal fun elCierreEspera(pasesConServidor: Int, cobrosPorSubir: Int): Boolean =
    cobrosPorSubir > 0 && pasesConServidor < PASES_DEL_CIERRE

/** La banda mientras la barrera 2 retiene un cierre. Texto IDÉNTICO en Android y en iOS. `null` = nada que decir. */
internal fun textoDelCierreQueEspera(ventasPorSubir: Int): String? = when {
    ventasPorSubir <= 0 -> null
    ventasPorSubir == 1 -> "El cierre de caja espera a que suba 1 venta"
    else -> "El cierre de caja espera a que suban $ventasPorSubir ventas"
}

/**
 * «El id local de una caja → el que le dio el servidor» (efectivo sin red en el turno correcto, 21-oct-2026).
 *
 * Un cobro guarda la caja con el id que el aparato tenía al cobrar; si la apertura no había llegado, es el LOCAL. Cuando el
 * servidor confirma ESA MISMA apertura, el cobro tiene que viajar con el id del servidor — aunque la reserva se haya escrito
 * después de la adopción, o la app se reinicie entre medio. [servidor] nulo = caja local sin equivalencia (su apertura no
 * ha llegado, o se adoptó la caja de OTRO aparato): el cobro sube sin el campo, como hoy.
 */
@Serializable
internal data class AliasDeCaja(
    val local: String,
    val servidor: String? = null,
    val en: Long,
    /** Salida A (A2): la llave local del `OPEN` de esta caja (`op.localId`), anotada al nacer. El SERVIDOR la resuelve a su gaveta. */
    val apertura: String? = null,
    /**
     * Codex a-código r2 #2: la gaveta del SERVIDOR a la que éste LIGÓ esta apertura (la de otro aparato). La usan la barrera del
     * cierre, para esperar los cobros de esta caja, y su corte ([CashDrawerRepository.EstadoDelCorte.noRegistrada]): [servidor] sigue
     * vacío, así que el cierre no viaja a esa gaveta; los retiros e ingresos hechos con ella ya abierta, sí ([colaTrasAdoptarLaCaja]).
     */
    val ligada: String? = null,
)

private val jsonDeLosAlias = Json { ignoreUnknownKeys = true }

/**
 * Los alias «caja local → caja del servidor» de una sucursal. Una sola lectura para el cajón y para la salida de `EN_VUELO`
 * (`SalidaDelApartado`), sin que ésta dependa del repositorio del cajón. Ilegibles = ninguno (queda en el log).
 */
internal fun leerAliasDeCajas(secureStorage: SecureStorage, sucursal: String): List<AliasDeCaja> = try {
    secureStorage.drawerSessionAliasesJson(sucursal)?.takeIf { it.isNotBlank() }
        ?.let { jsonDeLosAlias.decodeFromString(ListSerializer(AliasDeCaja.serializer()), it) } ?: emptyList()
} catch (e: Exception) {
    Log.e(TAG, "❌ Alias de cajas ilegibles: ${e.message}")
    emptyList()
}

/** Cuántos alias SIN USO se conservan. Los que nombra algo que todavía puede subir no se podan nunca. */
internal const val TOPE_DE_ALIAS_SIN_USO = 200

/**
 * La poda del alias: se conserva TODO alias que nombre algo que todavía se puede mandar ([referenciadas]: cobros en cualquier
 * estado menos SYNCED —FAILED incluido, porque el gerente lo puede reintentar—, intents pendientes y operaciones de la caja,
 * Codex r3 #4) y, de los demás, los [tope] más recientes. Función PURA; conserva el orden de la lista.
 */
internal fun aliasTrasPodar(lista: List<AliasDeCaja>, referenciadas: Set<String>, tope: Int = TOPE_DE_ALIAS_SIN_USO): List<AliasDeCaja> {
    val sinUsoQueQuedan = lista.filter { it.local !in referenciadas }.sortedByDescending { it.en }.take(tope).map { it.local }.toSet()
    return lista.filter { it.local in referenciadas || it.local in sinUsoQueQuedan }
}

/**
 * 🔴 ¿La caja que el servidor devolvió al LIGAR es la mía, que llegó por otro camino? (F2)
 *
 * Medido el 5-sep-2026: dos replays simultáneos mandaron dos `POST /open`; el segundo recibió
 * `cajaCreada:false` sobre la caja que el primero acababa de crear, y la pantalla dijo «Esta caja
 * ya estaba abierta · Se adoptó la caja abierta por Main Owner» sobre la caja del PROPIO cajero.
 * Con el candado de un solo vuelo ese caso desaparece, pero el mismo cuadro se repite cuando el
 * `OPEN` sí aterrizó y su respuesta se perdió: el reintento recibe `cajaCreada:false` sobre mi
 * propia caja.
 *
 * Tres condiciones, y la del FONDO es la que la vuelve razonable: dos tablets idénticas del mismo
 * local comparten `deviceName` («samsung SM-X133» es el MODELO, no una identidad de aparato) y
 * pueden compartir la sesión del dueño, así que mirar sólo aparato y persona callaría adopciones
 * reales a diario. Con el fondo dentro, la coincidencia exige además que las dos hayan abierto con
 * el MISMO monto.
 *
 * 🔴 **Desde N1 (5-sep-2026) la pregunta la contesta el SERVIDOR cuando puede:** el `POST /open`
 * lleva la `localId` de la apertura y el servidor hace echo de la llave con la que quedó guardada la
 * caja que devuelve ([leerLlaveDeLaApertura]). Con echo, «¿es MI apertura?» es una comparación de
 * llaves y el residuo de abajo desaparece: una llave ajena es una adopción aunque coincidan modelo,
 * cuenta y fondo, y mi propia llave nunca lo es.
 *
 * ⚠️ RESIDUO que SÓLO sigue vivo contra un servidor anterior a N1 (sin echo) o con una caja abierta
 * por una app sin llave: **dos aparatos del mismo modelo, con la misma cuenta y el mismo fondo
 * comparten caja SIN aviso.** Con fondos redondos ($500 es el fondo estándar) eso no es exótico. Ahí
 * lo que SÍ está garantizado: si el fondo difiere —que es justo cuando el dinero importa— el aviso
 * sale siempre.
 *
 * @param llaveDelServidor la llave con la que quedó guardada la apertura de la caja devuelta, o `null`
 *   si el servidor no la mandó. Función PURA: se prueba fila por fila sin red.
 */
internal fun esMiPropiaCaja(
    server: CashDrawerSessionEntity,
    op: PendingDrawerOp,
    miAparato: String,
    miStaffId: String,
    llaveDelServidor: String? = null,
): Boolean =
    if (llaveDelServidor != null) {
        llaveDelServidor == op.localId
    } else {
        server.deviceName == miAparato &&
            server.openedByStaffId == miStaffId &&
            server.startingAmountCents == op.amountCents
    }

/**
 * 🔴 ¿La caja que devolvió el servidor es LA MISMA APERTURA que ésta? (Codex apps r1 #3, como `esLaMismaApertura` de iOS.) Es la
 * pregunta del ALIAS «caja local → caja del servidor», más estricta que [esMiPropiaCaja]: sin eco, esa es una heurística (mismo
 * aparato, persona y fondo) y un alias equivocado mandaría los cobros de esta caja a la de otro aparato. Sólo la prueban la llave
 * igual o una caja que el servidor CREÓ con mi POST.
 */
internal fun esLaMismaApertura(op: PendingDrawerOp, llaveDelServidor: String?, creadaPorMiPOST: Boolean): Boolean {
    if (op.kind != "OPEN") return false
    val mia = op.localId?.takeIf { it.isNotEmpty() }
    if (llaveDelServidor != null) return mia != null && llaveDelServidor == mia
    return creadaPorMiPOST
}

/** Los movimientos que el servidor deduplica por `localId`. Un CLOSE no lleva llave. */
private val TIPOS_CON_LLAVE = setOf("PAY_IN", "PAY_OUT")

/** ¿Es una entrada de una versión anterior a la idempotencia, sin llave? */
internal fun necesitaLlaveLegada(op: PendingDrawerOp): Boolean =
    op.kind in TIPOS_CON_LLAVE && op.localId.isNullOrBlank()

/**
 * 🔴 UN MOVIMIENTO SIN `localId` NUNCA SE DESCARTA EN SILENCIO NI SE MANDA VACÍO (P2 #6).
 *
 * Las colas escritas por versiones anteriores a la idempotencia traen ingresos y retiros sin
 * llave. Android los descartaba con un `return CONFIRMADA` —dinero que se evaporaba sin que nadie
 * se enterara— y iOS los mandaba con `localId: ""`, que el servidor rechaza con 400. Dos formas
 * distintas de perder el mismo dinero.
 *
 * La llave se DERIVA de lo que la entrada ya tiene, así que es la misma en cada reintento y el
 * servidor puede deduplicar: `legacy-` + sha256(caja|tipo|hora|monto). Determinista a propósito —
 * un UUID nuevo por intento convertiría un reintento en un segundo retiro.
 */
internal fun localIdLegado(op: PendingDrawerOp): String =
    "legacy-" + sha256Hex("${op.sessionId}|${op.kind}|${op.at}|${op.amountCents}").take(32)

/** La cola con las llaves legadas ya puestas. Las entradas que ya tienen llave NO se tocan. */
internal fun conLlavesLegadas(cola: List<PendingDrawerOp>): List<PendingDrawerOp> =
    cola.map { if (necesitaLlaveLegada(it)) it.copy(localId = localIdLegado(it)) else it }

private fun sha256Hex(texto: String): String =
    java.security.MessageDigest.getInstance("SHA-256")
        .digest(texto.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

/**
 * 🔴 EL MOTIVO QUE VE EL CAJERO cuando su caja nunca llegó a existir en el servidor.
 *
 * Texto IDÉNTICO en Android y en iOS: es lo único que explica un movimiento que se hizo de verdad
 * y que el servidor no va a conocer nunca.
 */
internal const val MOTIVO_CAJA_NO_REGISTRADA: String =
    "Tu caja nunca quedó registrada: el negocio ya tenía otra abierta. Este movimiento no se puede enviar al servidor."

/**
 * 🔴 LA COLA DESPUÉS DE ADOPTAR UNA CAJA DEL SERVIDOR — y todo depende de DE QUIÉN es esa caja.
 *
 * **El defecto que esta función cierra (medido sobre Android 2.18.0 / iOS 1.10):** la tablet abre
 * sin red a las 10:22 y hace un retiro de $50 a las 10:30; a las 12:00 OTRO aparato abre la caja
 * del negocio. Al reconectar, el `POST /open` recibe 409, se adopta la caja ajena, y la cola se
 * mudaba ENTERA: el retiro salía con el `sessionId` de esa caja y el servidor —que sólo comprueba
 * el venue— se lo restaba a SU esperado. Un faltante fabricado del tamaño exacto del retiro.
 *
 * - [ventana] `null` ⇒ la caja adoptada ES la de esta apertura ([esMiPropiaCaja]): se muda TODO,
 *   como siempre. Sus entradas nacieron después de tocar «Abrir caja» y son suyas por construcción.
 * - [ventana] con valor ⇒ la caja es de OTRO. Sólo viaja lo que ocurrió MIENTRAS esa caja estaba
 *   abierta (`at >= ventana`, la MISMA cota con la que se mudan los eventos en
 *   `CashDrawerDao.repointEventsFrom`, para que la cola y Room no puedan divergir), **nunca el
 *   CIERRE** —firmaría el arqueo de la caja de otro con MI conteo— y **nunca la APERTURA**, que
 *   quien la reprodujo descarta porque ya hay caja.
 *
 * 🔴 Y lo que se queda atrás NO se borra ni se deja dando vueltas: se MARCA. Su caja no existe en
 * el servidor y no va a existir, así que reintentarlo sería un 404 eterno que detiene la corrida
 * en cada pasada, y borrarlo sería un descarte en silencio de dinero que sí salió del cajón. Lo
 * marcado es visible antes de cerrar ([OperacionRechazada]) y se cierra con «Ya lo vi».
 *
 * Función PURA: es la única forma de probar fila por fila las dos direcciones sin un servidor.
 */
internal fun colaTrasAdoptarLaCaja(
    cola: List<PendingDrawerOp>,
    deSesion: String,
    aSesion: String,
    ventana: Long?,
    ahora: Long,
    motivoHuerfano: String = MOTIVO_CAJA_NO_REGISTRADA,
    /**
     * 🔴 Codex llave r4 #1 (hz:de3ca3e4:D1): el CIERRE va atado a la caja que se contó. Sólo viaja si [aSesion] es el id del
     * servidor de ESA caja (su alias). Si no, se queda con su caja: el conteo de A nunca sale con el id de B.
     */
    cierreViaja: Boolean = false,
    /**
     * hz:fa9f0001:D1 (Codex r2 y r3 #1): la hora de la FILA de cada movimiento de [deSesion], por su llave. Con [ventana], la cola
     * decide con ella y no con su propio `at`: así el envío va a la misma caja que la fila de Room (`repointEventsFrom` usa la hora de
     * la fila). Un retiro de una versión anterior guardaba dos horas distintas; sin fila, se usa la del envío.
     */
    horaDeLaFila: Map<String, Long> = emptyMap(),
): List<PendingDrawerOp> {
    if (deSesion == aSesion) return cola
    return cola.map { op ->
        when {
            op.sessionId != deSesion -> op
            ventana == null && op.kind == "CLOSE" -> if (cierreViaja) op.copy(sessionId = aSesion) else op
            ventana == null -> op.copy(sessionId = aSesion)
            op.kind == "OPEN" -> op
            op.kind != "CLOSE" && (horaDeLaFila[op.localId] ?: op.at) >= ventana -> op.copy(sessionId = aSesion)
            op.rechazadaEn != null -> op
            else -> op.copy(rechazadaEn = ahora, motivoDelRechazo = motivoHuerfano)
        }
    }
}

/** Milisegundos que sólo avanzan: para medir esperas, nunca una hora del día. */
internal fun ahoraMs(): Long = System.nanoTime() / 1_000_000

/**
 * El aviso durable de que una apertura terminó ADOPTANDO la caja de alguien más (I1).
 *
 * Vive en disco, no en memoria: el cajero tiene que enterarse aunque la app se reinicie entre la
 * adopción y el momento en que mira la pantalla.
 */
@Serializable
internal data class AvisoDeAdopcion(
    /** El id de la caja del SERVIDOR que se adoptó. Es la identidad del aviso. */
    val sessionId: String,
    val openedByName: String,
    val openedAtMillis: Long,
    val fondoServidorCents: Int,
    val fondoLocalCents: Int,
)

@Singleton
class CashDrawerRepository @Inject constructor(
    private val dao: CashDrawerDao,
    private val secureStorage: SecureStorage,
    client: OkHttpClient,
    private val pendingCashSales: PendingCashSales,
    /**
     * 🔴 La conectividad ENTRA, no se adivina (ronda 2, N-P2-1) — pero sólo como PRE-CHEQUEO de
     * que el aparato tuviera red antes de intentar (ronda 3, R2-P2-1). Ver [hayRedDelAparato]: se
     * lee `isConnected`, jamás `isFullyConnected`, porque esa segunda bandera la apaga el
     * `ConnectivityInterceptor` durante el mismo POST que se está evaluando. Si el intento CONTÓ
     * o no lo decide su desenlace ([intentoLlegoALaRed]).
     */
    private val conectividad: ConnectivityMonitor,
    /** null sólo en pruebas con DAOs falsos (sin transacción). Hilt, y Guice en Windows, inyectan siempre la base real. */
    private val database: com.avoqado.pos.core.data.local.database.AvoqadoDatabase? = null,
    /** El papel pendiente de cada retiro. null sólo en pruebas que no lo miran; Hilt y Guice inyectan siempre el real. */
    private val comprobantes: ComprobantesDeRetiroPorImprimir? = null,
    /** Varias cajas (hz:de3ca3e4:D1): la caja del aparato (ajustes y sondeo). null en pruebas = siempre la principal. */
    private val cajaDelAparatoStore: CajaDelAparatoStore? = null,
) {
    /**
     * 🔴 hz:29f1cd57:D2 (Codex r6 y r7): a la caja sólo le contesta AVOQADO. Lo de un filtro de red o la página de un WiFi es «sin respuesta» en TODA
     * petición de aquí. Creerle daba por rechazado (403), por cerrado (404) o por registrado (200) lo que el SERVIDOR nunca vio. Si el cliente no se
     * deja copiar (pruebas), se usa tal cual.
     */
    private val client: OkHttpClient = runCatching { client.soloDeAvoqado() }.getOrDefault(client)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    /**
     * 🔴 SÓLO PARA PRUEBAS: el reloj de la barrera de la apertura por caja (el cierre ya no usa reloj: cuenta pases). En producción
     * es el del aparato; una prueba lo adelanta para vencer el tope sin esperar media hora (mismo patrón que
     * `PaymentSyncService.usarContextoDeSincronizacion`).
     */
    internal var reloj: () -> Long = { System.currentTimeMillis() }

    /**
     * Varias cajas (hz:de3ca3e4:D1): la caja en la que está HOY este aparato. null = la «Caja principal». Es el ÚNICO lugar donde el
     * repositorio la lee: mientras el aparato no elige caja, siempre la principal (como hoy); la Task 15 la conecta a la caja del
     * aparato que manda el SERVIDOR. 🔴 vc-r3-final #3: sólo cuando el SERVIDOR ya confirmó «varias cajas»
     * ([CajaDelAparatoStore.confirmadaDe]); con la versión mínima en null, null = la principal y la gaveta de Room, como hoy.
     * `var` para que una prueba lo pase a otra caja.
     */
    internal var cajaDelAparato: () -> CajaDelAparato? = { cajaDelAparatoStore?.confirmadaDe(venueId) }

    /** La caja de [cajaDelAparato] como la guarda Room: null = la principal. Con «Ninguna» no se usa: ver [enNinguna]. */
    private fun cajaActual(): String? = cajaDelAparato()?.takeUnless { it.ninguna }?.id

    /** El aparato está en «Ninguna»: no tiene gaveta, así que no toma sesión ni pregunta por una. */
    private fun enNinguna(): Boolean = cajaDelAparato()?.ninguna == true

    /** M2: el aparato está en «Ninguna» (no lleva caja): la pantalla de Caja no ofrece «Abrir caja» y [openSession] no abre. */
    fun aparatoEnNinguna(): Boolean = runCatching { enNinguna() }.getOrDefault(false)

    /** La sesión abierta de la caja de este aparato en [sucursal]; con «Ninguna», nunca hay. */
    private suspend fun sesionAbiertaDelAparato(sucursal: String): CashDrawerSessionEntity? =
        if (enNinguna()) null else cajaAbierta(sucursal, cajaActual())

    /**
     * hz:23d3f9ae:D2: la sesión abierta de [caja], sin las que ya se contaron. Todo lo que pregunta «¿qué caja está abierta?» pasa por aquí. La fusión
     * con el SERVIDOR ([adoptServerSession]) no: ésa sí necesita ver la apertura por subir, para mudar lo suyo.
     */
    private suspend fun cajaAbierta(sucursal: String, caja: String?): CashDrawerSessionEntity? {
        // La cola se mira antes Y después de leer la fila (Codex r2 #2): si en medio la apertura sube o la caja se cuenta, una de las dos la ve.
        val antes = yaContadas(sucursal, caja)
        val abierta = dao.getOpenSession(sucursal, caja) ?: return null
        val contadas = antes + yaContadas(sucursal, caja)
        return if (abierta.id !in contadas) abierta else masReciente(dao.getOpenSessions(sucursal, caja).filter { it.id !in contadas })
    }

    /**
     * Las aperturas de este aparato que siguen por subir y cuyo cajón ya se contó: detrás de ellas, en la cola, va el cierre de OTRA sesión de la
     * misma caja. Dos tabletas abrieron casi a la vez y aquí se contó la de la otra. La cola es el orden de los hechos y sobrevive a un reinicio.
     * En cuanto el SERVIDOR contesta esa apertura sale de la cola, y lo que él diga manda. La RECHAZADA se queda a la vista, como siempre: tiene
     * su aviso rojo con «Reintentar».
     */
    private suspend fun yaContadas(sucursal: String, caja: String?): Set<String> {
        val cola = pendientesDe(sucursal)
        val cierre = cola.indexOfLast { it.kind == "CLOSE" && filaDeLaCaja(it.sessionId)?.cajaId == caja }
        if (cierre < 0) return emptySet()
        // Codex r1 #1 y r2 #1: la que `/current` confirmó (sólo así nace un alias con [AliasDeCaja.servidor]) DESPUÉS de ese conteo está abierta de verdad,
        // aunque su OPEN siga en la cola. Confirmada antes, el SERVIDOR ya la había cerrado cuando dejó ver la que se contó: sólo hay una a la vez.
        val confirmadas = aliasDeCajas(sucursal).filter { it.servidor != null && it.en >= cola[cierre].at }.flatMap { listOf(it.local, it.servidor) }
        return cola.take(cierre)
            .filter { it.kind == "OPEN" && it.rechazadaEn == null && it.sessionId != cola[cierre].sessionId && it.sessionId !in confirmadas }
            .map { it.sessionId }.toSet()
    }

    /**
     * hz:d412f812:D1: ¿este cobro en efectivo se hizo DESPUÉS de contar su caja en este aparato, con el cierre todavía por subir? El SERVIDOR aún la
     * cree abierta y lo metería en ella: al llegar el cierre, el corte ya contado decía un faltante falso. Por eso viaja con `cajaDelCobro = NINGUNA`:
     * no entra a ningún cajón y sale en «Efectivo sin corte». Es la otra mitad de [cobrosPorSubirDe] (el cierre espera a los de ANTES), con el mismo
     * reloj. Se pregunta al mandar y nunca se guarda en la fila: la caja con que se cobró no cambia. El cierre RECHAZADO no cuenta: no se
     * reenvía, esa caja se vuelve a contar y ahí ya estará este dinero. Un cobro con [gaveta] ya dice a cuál va. Nunca lanza: por esto no se frena un cobro.
     */
    suspend fun seCobroTrasContar(sucursal: String, gaveta: String?, cajaDelCobro: String?, cobradoEn: Long = Long.MAX_VALUE): Boolean = try {
        val caja = cajaDelCobro?.takeIf { it.isNotBlank() } ?: CAJA_PRINCIPAL
        gaveta.isNullOrBlank() && caja != CAJA_NINGUNA && pendientesDe(sucursal).any {
            it.kind == "CLOSE" && it.rechazadaEn == null && it.at <= cobradoEn && (filaDeLaCaja(it.sessionId)?.cajaId?.takeIf(String::isNotBlank) ?: CAJA_PRINCIPAL) == caja
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    /**
     * hz:d412f812:D4: la caja que dice una devolución en EFECTIVO. [CAJA_NINGUNA] si la de este aparato ya se contó y su cierre sigue por subir: el
     * SERVIDOR aún la cree abierta, le restaba la devolución y el corte ya contado decía un sobrante falso. `null` = no se dice nada, como siempre.
     * Si no sube, va sin caja y sale en «Efectivo sin corte»: devolver no se frena. Nunca lanza.
     */
    suspend fun cajaDeLaDevolucion(): String? = try {
        CAJA_NINGUNA.takeIf { sigueSinSubirElConteo(venueId, cajaDelAparato()?.paraElCobro) }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /**
     * ¿Lo que se devuelva AHORA de [caja] caería en un corte ya contado? Con el turno siguiente ya abierto aquí el dinero sale de ÉSE: primero se
     * intenta subir el cierre (y su apertura detrás), esperándolo sólo [topeDeLaDevolucionMs].
     */
    suspend fun sigueSinSubirElConteo(sucursal: String, caja: String?): Boolean {
        if (!seCobroTrasContar(sucursal, null, caja)) return false
        try {
            if (sesionVigenteDelCobro(caja) != null) reproducirHasta(relojMonotonico() + topeDeLaDevolucionMs)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // No se pudo intentar: abajo se vuelve a preguntar a la cola.
        }
        return seCobroTrasContar(sucursal, null, caja)
    }

    /** Lo más que la cajera espera a que suba el cierre del turno anterior antes de devolver. */
    internal var topeDeLaDevolucionMs = 4_000L

    /** El mismo orden que [CashDrawerDao.getOpenSession]. */
    private fun masReciente(cajas: List<CashDrawerSessionEntity>): CashDrawerSessionEntity? =
        cajas.maxWithOrNull(compareBy<CashDrawerSessionEntity> { it.openedAt }.thenBy { it.id })

    private val venueId: String
        get() = secureStorage.venueId ?: ""

    /** Nombre del local para el encabezado del corte impreso. */
    val venueName: String
        get() = secureStorage.venueName?.takeIf { it.isNotBlank() } ?: "Avoqado"

    private val staffId: String
        get() = secureStorage.userId ?: ""

    private val staffName: String
        get() = nombreDeLaSesion(secureStorage)

    private val deviceName: String
        get() = "${Build.MANUFACTURER} ${Build.MODEL}"

    private val baseUrl: String
        get() = baseUrlDe(venueId)

    private fun baseUrlDe(sucursal: String) = "${ApiConstants.BASE_URL}/mobile/venues/$sucursal/cash-drawer"

    // MARK: - Session Queries

    /** La sesión abierta de la caja en la que está este aparato ([cajaActual]). */
    suspend fun getOpenSession(): CashDrawerSessionEntity? {
        return sesionAbiertaDelAparato(venueId)
    }

    /**
     * Varias cajas (Task 17): en «Ninguna», la caja que quedó ABIERTA en este aparato (la abrió antes de pasar a «Ninguna»). «Más» deja
     * «Caja» a la vista y la pantalla de Caja la enseña, para poder contarla y cerrarla (el cierre va por su id). Fuera de «Ninguna»,
     * null: ahí manda [getOpenSession]. Sólo Room, nunca la red. 🔴 No es para capturar cobros: un cobro en «Ninguna» no lleva gaveta.
     */
    suspend fun sesionQueQuedoAbierta(): CashDrawerSessionEntity? {
        val sucursal = venueId
        if (sucursal.isBlank() || !enNinguna()) return null
        return masReciente(dao.getOpenSessionsDeTodasLasCajas(sucursal).filter { it.id !in yaContadas(sucursal, it.cajaId) })
    }

    /**
     * El nombre de la caja [cajaId] para el papel del corte («Caja: Barra»). null = la principal (no se imprime) o no se sabe: el
     * aparato sólo conoce el nombre de SU caja.
     */
    fun nombreDeLaCaja(cajaId: String?): String? {
        val id = cajaId?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { cajaDelAparato() }.getOrNull()?.takeIf { it.id == id }?.nombre?.takeIf { it.isNotBlank() }
    }

    // MARK: - La puerta del cobro (Task 16, hz:de3ca3e4:D1)

    /**
     * La sesión (gaveta) vigente de la caja [cajaId] (null = la principal), como la decide [PuertaDeLaCaja.sesionVigente]. Salida A
     * (hz:de3ca3e4:D1): la gaveta propia gana sólo mientras su apertura sigue sin confirmar en la cola (por sus ids relacionados) o
     * se confirmó sin foto; si no, la última foto aplicada; si no hay, Room. Nunca toca la red.
     */
    suspend fun sesionVigenteDeLaCaja(cajaId: String?): String? {
        val sucursal = venueId
        val caja = cajaId?.takeIf { it.isNotBlank() }
        val antes = yaContadas(sucursal, caja)
        val enRoom = cajaAbierta(sucursal, caja)
        val almacen = cajaDelAparatoStore
        // vc-r6 #5: lo propio es una GAVETA (con su alias), no la caja. La propia se encuentra aunque Room ponga otra primero (la hora
        // de una apertura sin red es la del aparato).
        val abiertas = if (enRoom == null) emptyList() else dao.getOpenSessions(sucursal, caja)
        val contadas = antes + yaContadas(sucursal, caja)
        val propia = abiertas.filter { it.id !in contadas }
            .sortedWith(compareByDescending<CashDrawerSessionEntity> { it.openedAt }.thenByDescending { it.id })
            .firstOrNull { s ->
                val ids = idsRelacionados(s.id)
                aperturaEnLaCola(ids, sucursal) || almacen != null && almacen.aperturaSinFotoGana(sucursal, ids)
            }
        val foto = almacen?.fotoContestada(sucursal)
        val abiertaSegunLaFoto = foto?.takeIf { !it.ninguna && it.id?.takeIf { id -> id.isNotBlank() } == caja }
            ?.abierta?.sesionId?.takeIf { it.isNotBlank() }
        return com.avoqado.pos.cashdrawer.domain.PuertaDeLaCaja.sesionVigente(
            cajaId = caja,
            foto = foto,
            sesionEnRoom = (propia ?: enRoom)?.id,
            propiaGana = propia != null,
            esLaDeRoom = { id -> enRoom != null && (id == enRoom.id || idDeCajaParaElServidor(enRoom.id, sucursal) == id) },
            cierrePropioGana = abiertaSegunLaFoto != null && cierrePropioGana(abiertaSegunLaFoto, sucursal),
        )
    }

    /** ¿Este aparato cerró la gaveta [sesion] (aquí está CERRADA) y su cierre sigue en la cola sin rechazo? */
    private suspend fun cierrePropioGana(sesion: String, sucursal: String): Boolean = try {
        val ids = idsRelacionados(sesion)
        val cerradaAqui = ids.any { id -> dao.getSession(id)?.let { it.status == CashDrawerStatus.CLOSED.name && it.venueId == sucursal } == true }
        cerradaAqui && pendientesDe(sucursal).any { it.kind == "CLOSE" && it.rechazadaEn == null && it.sessionId in ids }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    /**
     * La gaveta de un cobro por la caja con que EMPEZÓ ([cajaDelCobro] = `PRINCIPAL`, `NINGUNA` o el id; sección 2 de la revisión de
     * la Task 15): nunca la caja actual del aparato. null = el aparato no conocía su caja al empezar: la de hoy, como antes.
     */
    suspend fun sesionVigenteDelCobro(cajaDelCobro: String?): String? = when (cajaDelCobro?.takeIf { it.isNotBlank() }) {
        null -> if (enNinguna()) null else sesionVigenteDeLaCaja(cajaActual())
        CAJA_NINGUNA -> null
        CAJA_PRINCIPAL -> sesionVigenteDeLaCaja(null)
        else -> sesionVigenteDeLaCaja(cajaDelCobro)
    }

    /** hz:0e9fdf20:D24 · La caja abierta de este aparato, para mover dinero que registra el SERVIDOR (el anticipo de una cita). */
    sealed interface CajaParaElServidor {
        /** [id], como la conoce el SERVIDOR. */
        data class Abierta(val id: String) : CajaParaElServidor
        data object Cerrada : CajaParaElServidor
        /** Se abrió sin internet y su apertura todavía no llega. */
        data object PorSubir : CajaParaElServidor
        /** Este aparato no lleva caja. */
        data object Ninguna : CajaParaElServidor
    }

    /**
     * [preguntando]: si aquí no consta una abierta, otra caja pudo abrirla y este aparato todavía no saberlo: antes de mandar a abrirla se
     * le pregunta al SERVIDOR (≤4 s, y guarda su foto). Sin [efectivoAntesDeAbrir]: ése espera lo que falte de subir, sin tope.
     */
    suspend fun cajaParaElServidor(preguntando: Boolean = false): CajaParaElServidor {
        if (enNinguna()) return CajaParaElServidor.Ninguna
        var sesion = sesionVigenteDelCobro(null)
        if (sesion == null && preguntando) {
            withContext(Dispatchers.IO) { runCatching { leerAntesDeAbrir(venueId, cajaActual() ?: CAJA_PRINCIPAL, guardarFoto = true) } }
            sesion = sesionVigenteDelCobro(null)
        }
        if (sesion == null) return CajaParaElServidor.Cerrada
        val id = idDeCajaParaElServidor(sesion) ?: run {
            sincronizarCajonPrimero()
            idDeCajaParaElServidor(sesion)
        }
        return id?.let(CajaParaElServidor::Abierta) ?: CajaParaElServidor.PorSubir
    }

    /**
     * Un movimiento que ya registró el SERVIDOR: entra a la caja de este aparato al momento, para que su corte lo cuente aunque la
     * siguiente lectura tarde. Con el id del SERVIDOR, así que repetirlo o leerlo después no lo suma dos veces.
     */
    suspend fun guardarMovimientoDelServidor(movimiento: JsonObject) {
        val delServidor = movimiento["sessionId"]?.jsonPrimitive?.contentOrNull ?: return
        val caja = idsRelacionados(delServidor).firstNotNullOfOrNull { dao.getSession(it) } ?: return
        dao.insertEvent(parseEventFromApi(movimiento, caja.id, caja.venueId))
    }

    /** ¿La apertura de la gaveta [ids] (su id local y el del servidor) sigue en la cola sin rechazo (sin confirmar)? */
    private fun aperturaEnLaCola(ids: Set<String>, sucursal: String): Boolean =
        runCatching { pendientesDe(sucursal).any { it.kind == "OPEN" && it.sessionId in ids && it.rechazadaEn == null } }.getOrDefault(false)

    /**
     * Lo cobrado en efectivo en la caja del aparato antes de abrirla hoy, para la hoja «Abrir caja «X»»: SÓLO lo que diga el SERVIDOR
     * (`/current.efectivoAntesDeAbrir`, con un tope corto). La app no suma lo de su cola (vc-r4 #4, founder: opción C): eso lo suma el
     * SERVIDOR cuando le llega. null = no contestó; con `cents` 0, contestó que nada. Con una apertura de este aparato por subir espera a
     * que suba, sin tope propio: lo pone la hoja. Nunca lanza, y corre en IO: ni la red ni el candado de la cola detienen la pantalla.
     * [guardarFoto] = la hoja del cobro, que con esa foto vuelve a preguntarle a la puerta; la de «Caja» no la usa y no espera al disco.
     */
    suspend fun efectivoAntesDeAbrir(guardarFoto: Boolean = true): com.avoqado.pos.cashdrawer.domain.EfectivoAntesDeAbrir? =
        withContext(Dispatchers.IO) {
            runCatching {
                val sucursal = venueId
                if (sucursal.isBlank() || enNinguna()) return@runCatching null
                // Con una apertura de este aparato por subir, el SERVIDOR contesta con el efectivo de ESA caja como si nadie la hubiera abierto, y
                // restarlo deja un sobrante falso (hz:nube0000:nadb8e1e, r4 #1): primero sube, luego se pregunta. Sólo la apertura: con la caja
                // abierta allá el SERVIDOR contesta que nada y, cerrada, lo que la siguiente va a sumar. Un cierre o un retiro en la cola no lo
                // cambian, y esconder por ellos lo de hoy es un faltante falso (r5 #1, r6 #1 y #2). La rechazada no va a subir, salvo que ya
                // hayan tocado «Reintentar» (r7 #1).
                while (pendientesDe(sucursal).any { it.kind == "OPEN" && (it.rechazadaEn == null || llaveDe(it) in reintentando) }) delay(250)
                leerAntesDeAbrir(sucursal, cajaActual() ?: CAJA_PRINCIPAL, guardarFoto)
            }.getOrNull()
        }

    /** La respuesta del SERVIDOR a «¿qué se cobró antes de abrir?». null = no contestó a tiempo; `cents` 0 = nada. */
    private suspend fun leerAntesDeAbrir(
        sucursal: String,
        caja: String,
        guardarFoto: Boolean,
    ): com.avoqado.pos.cashdrawer.domain.EfectivoAntesDeAbrir? {
        val request = Request.Builder()
            .url("${baseUrlDe(sucursal)}/current".toHttpUrl().newBuilder().addQueryParameter("caja", caja).build())
            .get()
            .build()
        val hasta = reloj()
        // 🔴 `leerCancelable` y no `execute()` (hz:nube0000:nadb8e1e): renovar la sesión corre DENTRO de la llamada, hasta 15 s, y el tope de la
        // llamada no la corta: la hoja se quedaba en «Revisando…» y nadie podía abrir la caja.
        val (code, body) = withTimeoutOrNull(TimeUnit.SECONDS.toMillis(TOPE_ANTES_DE_ABRIR_S)) { client.leerCancelable(request) } ?: return null
        if (code !in 200..299 || body.isBlank()) return null
        val raiz = json.parseToJsonElement(body).jsonObject
        // Salida A (r2 #3): este `/current` también trae la foto; aplicarla deja que la hoja vuelva a preguntarle a la puerta y se cierre
        // sola si otra caja ya abrió la gaveta. Sólo la foto: Room no se toca aquí.
        if (guardarFoto) guardarFotoDe(raiz, sucursal, OrigenDeLaFoto.ACTUAL)
        val antes = raiz["efectivoAntesDeAbrir"] as? JsonObject ?: return com.avoqado.pos.cashdrawer.domain.EfectivoAntesDeAbrir(0, hasta, hasta)
        val cents = antes["cents"]?.jsonPrimitive?.doubleOrNull?.roundToInt() ?: return null
        val desde = antes["desde"]?.jsonPrimitive?.content?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
            ?: return null
        return com.avoqado.pos.cashdrawer.domain.EfectivoAntesDeAbrir(cents, desde, hasta)
    }

    // MARK: - Tender breakdown (corte de caja — all payment methods, not just cash)

    /** One tender row for the corte's "Desglose por método de pago". */
    /**
     * @param totalCents lo cobrado por ese método, propina INCLUIDA — es lo que
     *   entró y, en efectivo, lo que está físicamente en el cajón.
     * @param tipsCents cuánto de ese total fue propina. Viaja aparte porque la
     *   propina NO es dinero del negocio: se le entrega al mesero. Un corte que la
     *   suma sin distinguirla hace que el cajón "cuadre" con dinero que se va a
     *   repartir.
     */
    data class TenderRow(val method: String, val totalCents: Int, val tipsCents: Int = 0)

    /**
     * hz:80ad6cb1:D1: un renglón del corte en tres partes («Corte que cuadra con el banco»). [seccion]: `EFECTIVO`, `AVOQADO` («Lo
     * deposita Avoqado») u `OTRAS`; una que la app no conoce se pinta en «Otras formas de pago». [etiqueta] es el nombre que ve el
     * dueño («Tarjeta de crédito», «Uber Eats»); [method] decide el conteo ciego, como hoy.
     */
    data class RenglonPorOrigen(val seccion: String, val etiqueta: String, val method: String, val totalCents: Int, val tipsCents: Int = 0)

    /**
     * hz:80ad6cb1:D1: el desglose de UNA lectura del SERVIDOR. Es la lista de [TenderRow] de siempre (pantalla, parcial y papel la
     * reciben igual) y, cuando la sucursal tiene prendido el corte en tres partes (o el corte firmado lo trae en su foto), lleva
     * pegado [porOrigen] de ESA misma lectura: el papel nunca junta filas de una lectura con partes de otra. Cualquier copia o
     * filtro de la lista lo pierde y el corte sale como hoy, nunca a medias.
     *
     * [prendido] (Codex r8 #1): la sucursal tiene prendido el corte en tres partes, pero esta lectura salió por método (la base tardó
     * o hay demasiados grupos). El corte sale como hoy y el conteo ciego sigue sin enseñar lo que esconden las tres partes.
     */
    class Desglose(
        val filas: List<TenderRow>,
        val porOrigen: List<RenglonPorOrigen>? = null,
        val prendido: Boolean = false,
    ) : List<TenderRow> by filas {
        // Igual a cualquier lista con las mismas filas (contrato de List); entre dos Desglose también cuentan [porOrigen] y
        // [prendido], para que la pantalla se entere si la segunda lectura trae las partes y la primera no.
        override fun equals(other: Any?): Boolean =
            if (other is Desglose) filas == other.filas && porOrigen == other.porOrigen && prendido == other.prendido else filas == other
        override fun hashCode(): Int = filas.hashCode()
        override fun toString(): String = "Desglose(filas=$filas, porOrigen=$porOrigen, prendido=$prendido)"
    }

    /**
     * hz:80ad6cb1:D1: `porOrigen` de la respuesta, o `null` (el corte sale como hoy) si no viene, si un renglón no se entiende o si
     * no suma, método por método, lo mismo que [filas]: unas partes que no cuadran con el desglose de arriba no se enseñan.
     */
    internal fun leerPorOrigen(data: JsonObject, filas: List<TenderRow>): List<RenglonPorOrigen>? {
        return runCatching {
            val arr = data["porOrigen"] as? JsonArray ?: return null
            // Codex r7 #8: estricto. Un campo de otro tipo («"tips":"sin dato"», un número en texto) descarta TODO `porOrigen` y el
            // corte sale por método, como hoy: nunca se adivina un 0.
            fun JsonObject.texto(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
            fun JsonObject.centavos(k: String) =
                (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.let { (it * 100).roundToInt() }
            val renglones = arr.map { el ->
                val obj = el as? JsonObject ?: return null
                RenglonPorOrigen(
                    seccion = obj.texto("seccion") ?: return null,
                    etiqueta = obj.texto("etiqueta")?.takeIf { it.isNotBlank() } ?: return null,
                    method = obj.texto("method") ?: return null,
                    totalCents = obj.centavos("total") ?: return null,
                    tipsCents = obj.centavos("tips") ?: return null,
                )
            }
            val metodos = (filas.map { it.method } + renglones.map { it.method }).toSet()
            val cuadra = metodos.all { m ->
                renglones.filter { it.method == m }.let { r -> r.sumOf { it.totalCents } to r.sumOf { it.tipsCents } } ==
                    filas.filter { it.method == m }.let { f -> f.sumOf { it.totalCents } to f.sumOf { it.tipsCents } }
            }
            if (!cuadra) Log.e(TAG, "❌ porOrigen no cuadra con tenderBreakdown: el corte sale por método")
            renglones.takeIf { cuadra }
        }.getOrNull()
    }

    /**
     * Payments grouped by method for the session window [fromMillis, toMillis].
     * The drawer only tracks CASH physically, so card/other totals come from the
     * server's payment records. Returns empty on any failure (corte still renders).
     */
    /**
     * Desglose por método de pago de la ventana del corte.
     *
     * 🔴 `null` = NO SE PUDO consultar (sin red, 4xx/5xx, cuerpo ilegible). Una lista VACÍA es un dato
     * legítimo y distinto: el server contestó 200 y **no hubo cobros** en esa ventana. Antes las tres
     * cosas devolvían `emptyList()` y la pantalla las leía todas como "sin conexión" — el founder vio
     * "Sin conexión" y un botón de Reintentar teniendo internet, en un corte que simplemente no tuvo
     * ventas (28-ago). La UI no puede mentir sobre por qué falta un dato.
     */
    suspend fun getTenderBreakdown(fromMillis: Long, toMillis: Long, sesionId: String? = null): List<TenderRow>? {
        if (venueId.isEmpty()) return null
        // hz:ae1ef5f1:D7: el SERVIDOR no conoce esta caja y contestaría por hora, con los cobros del otro aparato. Los suyos cuentan en la otra.
        if (sesionId != null && nuncaQuedoRegistrada(sesionId)) return emptyList()
        return try {
            val from = java.time.Instant.ofEpochMilli(fromMillis).toString()
            val to = java.time.Instant.ofEpochMilli(toMillis).toString()
            // Varias cajas (vc-r1 #10): los pagos de LA sesión que se pinta o reimprime, no los de la caja actual del aparato.
            // Un id local (UUID sin alias) no lo conoce el SERVIDOR: no viaja.
            val sesion = (sesionId ?: sesionQueAbrioEn(fromMillis))?.let { idDeCajaParaElServidor(it, venueId) }
                ?.takeIf { runCatching { UUID.fromString(it) }.isFailure }
            val url = "$baseUrl/tender-breakdown".toHttpUrl().newBuilder()
                .addQueryParameter("from", from)
                .addQueryParameter("to", to)
                .apply { sesion?.let { addQueryParameter("sesionId", it) } }
                .build()
            val request = Request.Builder().url(url).get().build()
            val (code, body) = withContext(Dispatchers.IO) {
                val response = client.leerConTope(request)
                response.code to (response.body?.string() ?: "")
            }
            if (code !in 200..299 || body.isEmpty()) {
                Log.e(TAG, "❌ tender-breakdown failed: $code")
                return null
            }
            val root = json.decodeFromString<JsonObject>(body)
            val data = root["data"]?.jsonObject ?: return null
            val arr = data["tenderBreakdown"]?.jsonArray ?: return null
// 🔴 Un renglón que no se entiende invalida el DESGLOSE ENTERO, no se salta.
            //
            // Saltárselo (`mapNotNull`) tenía dos formas de mentir, las dos silenciosas: si fallan
            // TODOS, la lista sale vacía y la pantalla la lee como "no hubo cobros" —quitando
            // incluso el botón de reintentar—; y si falla sólo alguno, el corte subestima las
            // ventas sin decirlo. Un corte de caja incompleto que se ve completo es peor que uno
            // que admite no haber podido consultarse (Codex, 4ª auditoría).
            val filas = arr.map { el ->
                val obj = el.jsonObject
                val method = obj["method"]?.jsonPrimitive?.contentOrNull ?: return@map null
                val dollars = obj["total"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                val tips = obj["tips"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                // 🔴 `roundToInt`, NUNCA `toInt()`: `toInt()` TRUNCA, y el binario no representa
                // exacto $2.30 (2.2999…) ⇒ 229 en vez de 230; 4.06 → 405; 19.99 → 1998. Un centavo
                // por renglón, siempre a la baja, en el papel que se queda en el cajón. El resto
                // del archivo ya redondeaba (fondo, conteo, sobrante) y iOS también.
                TenderRow(
                    method = method,
                    totalCents = (dollars * 100).roundToInt(),
                    tipsCents = (tips * 100).roundToInt(),
                )
            }
            if (filas.any { it == null }) {
                Log.e(TAG, "❌ tender-breakdown con ${filas.count { it == null }} renglón(es) ilegibles: se reporta como NO consultado")
                return null
            }
            // Sólo un `true` de JSON cuenta (nunca el texto "true"): ante la duda, el conteo ciego de hoy.
            val prendido = (data["corteQueCuadra"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == true
            filas.filterNotNull().let { Desglose(it, leerPorOrigen(data, it), prendido) }
        } catch (e: Exception) {
            Log.e(TAG, "❌ tender-breakdown error: ${e.message}")
            null
        }
    }

    /**
     * «Ventas por categoría» de la caja [sesionId] de [sucursal] (hz:310453f8:D3). Aparte del desglose a propósito: es opcional, y si falla
     * el corte sale igual. Se puede cancelar: quien imprime no la espera más de su tope.
     */
    suspend fun getCategoriasDelCorte(sesionId: String, sucursal: String = venueId): VentasPorCategoria {
        if (sucursal == venueId && nuncaQuedoRegistrada(sesionId)) return VentasPorCategoria.SinSoporte // nunca «aparecerán» (hz:ae1ef5f1:D7)
        // Un id local (UUID sin alias) no lo conoce el SERVIDOR.
        val sesion = idDeCajaParaElServidor(sesionId, sucursal)?.takeIf { runCatching { UUID.fromString(it) }.isFailure }
        if (sucursal.isEmpty() || sesion == null) return VentasPorCategoria.NoDisponible
        return try {
            val url = "${baseUrlDe(sucursal)}/category-breakdown".toHttpUrl().newBuilder().addQueryParameter("sesionId", sesion).build()
            // El tope va en la corrutina y no en la llamada: con tope propio, dejar de esperarla contaría como servidor caído
            // (`ConnectivityInterceptor`) y todo el POS diría «Sin conexión».
            val (code, body) = withTimeoutOrNull(TOPE_DE_LECTURA_DE_LA_CAJA_S * 1_000) {
                client.newCall(Request.Builder().url(url).get().build()).respuestaCancelable()
            } ?: return VentasPorCategoria.NoDisponible
            // Un SERVIDOR sin esta ruta contesta 404 sin `code`; los 404 de negocio sí lo traen.
            val sinRuta = code == 404 &&
                runCatching { json.decodeFromString<JsonObject>(body)["code"]?.jsonPrimitive?.contentOrNull }.getOrNull() == null
            when {
                sinRuta -> VentasPorCategoria.SinSoporte
                code !in 200..299 -> VentasPorCategoria.NoDisponible.also { Log.e(TAG, "❌ category-breakdown failed: $code") }
                else -> leerCategorias(json.decodeFromString<JsonObject>(body).getValue("data").jsonObject)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "❌ category-breakdown error: ${e.message}")
            VentasPorCategoria.NoDisponible
        }
    }

    /** Un renglón que no se entiende truena y deja la lista entera en «no se pudo consultar»: a medias parecería completa. */
    private fun leerCategorias(data: JsonObject): VentasPorCategoria {
        if (data.getValue("oculto").jsonPrimitive.boolean) return VentasPorCategoria.Ocultas
        fun centavos(o: JsonObject) = (o.getValue("total").jsonPrimitive.double * 100).roundToInt()
        return VentasPorCategoria.Lista(
            renglones = data.getValue("categorias").jsonArray.map { it.jsonObject }.map { r ->
                VentasPorCategoria.Renglon(
                    nombre = r.getValue("nombre").jsonPrimitive.contentOrNull ?: error("categoría sin nombre"),
                    unidades = r["unidades"]?.jsonPrimitive?.doubleOrNull?.roundToInt(),
                    totalCents = centavos(r),
                )
            },
            totalCents = centavos(data),
        )
    }

    // MARK: - End of day ("Cierre del día")

    /**
     * hz:117e7d39:D12: el día de negocio (de 4:00 a. m. a 4:00 a. m.), el mismo de «Reportes». Sin la marca el SERVIDOR corta a
     * medianoche, como siguen las apps viejas.
     */
    private val CIERRE_POR_DIA_DE_NEGOCIO = "?diaDeNegocio=1"

    /**
     * Fetches the end-of-day summary: the day's sales by tender + the blockers
     * (open checks, open drawers, clocked-in staff). Read-only; null on failure.
     */
    suspend fun getEndOfDay(): EndOfDaySummary? {
        if (venueId.isEmpty()) return null
        return try {
            val url = "${ApiConstants.BASE_URL}/mobile/venues/$venueId/end-of-day$CIERRE_POR_DIA_DE_NEGOCIO"
            val request = Request.Builder().url(url).get().build()
            val (code, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }
            if (code !in 200..299 || body.isEmpty()) {
                Log.e(TAG, "❌ end-of-day failed: $code")
                return null
            }
            json.decodeFromString(EndOfDayResponse.serializer(), body).data
        } catch (e: Exception) {
            Log.e(TAG, "❌ end-of-day error: ${e.message}")
            null
        }
    }

    /**
     * El «Cierre del día» de UNA sucursal dicha por quien llama, no de la sucursal activa (hz:ddfcd1d0:D2). Lo usa el papel del
     * corte: la consulta se hace para la sucursal de la CAJA que se imprime, aunque el usuario cambie de sucursal mientras tanto.
     *
     * A diferencia de [getEndOfDay], esta llamada se cancela DE VERDAD: si quien la espera se rinde (el tope del corte), la
     * conexión se suelta en ese momento en vez de quedarse hasta que venza el cliente HTTP. Null si falla.
     */
    suspend fun getEndOfDayDe(sucursal: String): EndOfDaySummary? {
        if (sucursal.isEmpty()) return null
        return try {
            val request = Request.Builder().url("${ApiConstants.BASE_URL}/mobile/venues/$sucursal/end-of-day$CIERRE_POR_DIA_DE_NEGOCIO").get().build()
            val (code, body) = client.newCall(request).respuestaCancelable()
            if (code !in 200..299 || body.isEmpty()) {
                Log.e(TAG, "❌ end-of-day (corte) failed: $code")
                return null
            }
            json.decodeFromString(EndOfDayResponse.serializer(), body).data
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "❌ end-of-day (corte) error: ${e.message}")
            null
        }
    }

    /** Código y cuerpo de la respuesta. Cancelar la corrutina cancela la llamada HTTP ([okhttp3.Call.cancel]). */
    private suspend fun okhttp3.Call.respuestaCancelable(): Pair<Int, String> =
        kotlinx.coroutines.suspendCancellableCoroutine { espera ->
            espera.invokeOnCancellation { cancel() }
            enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (espera.isActive) espera.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val leido = runCatching { response.use { it.code to (it.body?.string() ?: "") } }
                    if (espera.isActive) espera.resumeWith(leido)
                }
            })
        }

    // MARK: - Sync from API

    /**
     * Fetch open session + events from API and update Room.
     *
     * 🔴 Se llama CADA VEZ que se entra a Caja (`CashDrawerViewModel.alEntrar`), no sólo al crear
     * el ViewModel: el egreso de un reembolso, la venta en efectivo cobrada en la terminal o en
     * otro aparato los escribe el SERVIDOR, y la única forma de que lleguen al corte es esta.
     * Testarudo, 28-sep-2026: el ViewModel vivía días, la tablet no preguntó en dos días y el
     * corte marcó un «Faltante $145» que el servidor tenía en $0.00.
     *
     * @return `true` si el servidor contestó sobre la caja abierta (haya o no una); `false` sin
     *   red o con una respuesta ilegible — entonces lo que se ve es sólo lo que sabe este aparato,
     *   y el corte lo tiene que DECIR.
     *
     * [alDia]: la vuelta de cada 30 s con Caja a la vista. De las cajas cerradas sólo pregunta por la última ([ponerElHistorialAlDia]).
     */
    suspend fun syncFromApi(alDia: Boolean = false): Boolean {
        if (venueId.isEmpty()) return false
        // 🔴 Varias cajas (hz:de3ca3e4:D1): de un solo vuelo. Si ya hay una sincronización en curso, ésta espera a que termine y se
        // queda con su resultado, sin pedir otra vez `/current` ni `/history`: dos respuestas cruzadas de la misma caja no se aplican.
        // M1 (revisión de la Task 13): el resultado ajeno sólo vale si fue de la MISMA sucursal y la MISMA caja; si el aparato cambió
        // de caja mientras esperaba, repite con la suya.
        while (true) {
            if (candadoDelSync.tryLock()) {
                return try {
                    val clave = claveDelSync()
                    sincronizarConElServidor(cajaActual(), enNinguna(), alDia).also { ultimoVuelo = Vuelo(clave, it, completo = !alDia) }
                } finally {
                    candadoDelSync.unlock()
                }
            }
            candadoDelSync.withLock { }
            val vuelo = ultimoVuelo
            // hz:054be7fb:D1: una vuelta de [alDia] no trajo el historial entero: a quien lo necesita no le sirve.
            if (vuelo != null && vuelo.clave == claveDelSync() && (alDia || vuelo.completo)) return vuelo.contesto
        }
    }

    private fun claveDelSync(caja: String? = cajaActual(), ninguna: Boolean = enNinguna(), sucursal: String = venueId): String =
        "$sucursal|" + if (ninguna) CAJA_NINGUNA else (caja ?: CAJA_PRINCIPAL)

    private val candadoDelSync = Mutex()

    /** El último vuelo de [syncFromApi]: su [clave] (sucursal|caja), si el SERVIDOR contestó y si pidió el historial [completo]. */
    private class Vuelo(val clave: String, val contesto: Boolean, val completo: Boolean)

    @Volatile
    private var ultimoVuelo: Vuelo? = null

    /**
     * hz:ddb06eb6:D3: la última vez que el SERVIDOR contestó por la caja abierta: a qué hora SALIÓ la pregunta ([ahoraMs]) y de qué
     * sucursal y caja era ([clave]). Es de todo el aparato: cada pantalla que espera decide si es de su visita. Se anota antes de pedir
     * el historial, y con la caja ya guardada.
     */
    data class RespuestaDeLaCaja(val clave: String, val preguntadaA: Long)

    /** Una respuesta de otra sucursal, o de la caja que este aparato tenía antes, no dice nada de la de ahora. */
    fun esDeEstaCaja(respuesta: RespuestaDeLaCaja): Boolean = respuesta.clave == claveDelSync()

    private val _respuestaDeLaCaja = MutableStateFlow<RespuestaDeLaCaja?>(null)
    val respuestaDeLaCaja: StateFlow<RespuestaDeLaCaja?> = _respuestaDeLaCaja.asStateFlow()

    private suspend fun sincronizarConElServidor(cajaPedida: String?, sinCaja: Boolean, alDia: Boolean): Boolean {
        return try {
            reproducirCierresPendientes()
            // «Ninguna» no tiene caja abierta que preguntar (`/current` no la acepta): sólo el historial.
            if (sinCaja) {
                if (alDia) ponerElHistorialAlDia() else syncHistory()
                return true
            }
            // D9: las candidatas se fijan ANTES de preguntar (Codex apps r15 #2: una caja abierta y confirmada mientras viajaba un
            // «ninguna» viejo no es de las que cerró otro aparato). Varias cajas: todo de UNA caja, la del aparato al empezar; el
            // «ninguna» de esa caja nunca cierra la sesión de otra.
            val sucursal = venueId
            val candidatas = cajasQuePudoCerrarOtroAparato(cajaPedida)
            val preguntadaA = ahoraMs()
            val caja = syncCurrentSession(cajaPedida)
            if (caja is CajaDelServidor.NoHayNinguna && venueId == sucursal) cerrarLasQueCerroOtroAparato(candidatas)
            // La clave, de lo que se preguntó: el sondeo pudo cambiar la caja del aparato mientras tanto.
            _respuestaDeLaCaja.value = RespuestaDeLaCaja(claveDelSync(cajaPedida, sinCaja, sucursal), preguntadaA)
            // D7 (Codex r3 #3): el historial son las cajas CERRADAS. Que tarde o falle no le quita lo confirmado a la caja abierta:
            // si no, el corte parcial salía «SIN CONEXIÓN» con el servidor sano.
            try {
                if (alDia) ponerElHistorialAlDia() else syncHistory()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "⚠️ Historial sin respuesta: ${e.message}")
            }
            caja !is CajaDelServidor.NoSeSupo && caja !is CajaDelServidor.NoExiste
        } catch (e: Exception) {
            Log.e(TAG, "❌ Sync from API error: ${e.message}")
            false
        } finally {
            avisarCambio()
        }
    }

    /** `internal` para que una prueba meta la consulta de `/current` justo entre encolar el cierre y cerrarlo aquí (Codex llave r4 #1). */
    internal suspend fun syncCurrentSession(caja: String? = cajaActual()): CajaDelServidor = pedirCajaAbiertaAlServidor(caja = caja)

    /**
     * 🔴 D9 (iPad, 24-oct-2026; Codex apps r14 #1): `/current` es del NEGOCIO (`findFirst status OPEN`). Si dice que no hay
     * ninguna, la caja que aquí sigue abierta con id del SERVIDOR la cerró otro aparato: se marca cerrada sin esperar a
     * encontrarla en el historial, que es paginado (20) — [syncHistory] trae su corte si está entre las recientes. La provisional
     * (id local, o con su apertura todavía en la cola) no se toca: el servidor no la conoce. Espejo de iOS.
     *
     * 🔴 Codex apps r15: las candidatas son las que ya tenían id del servidor ANTES de preguntar (una caja confirmada mientras
     * viajaba la respuesta no es de ésas), sólo si la sucursal no cambió en medio, y el cierre es condicional (sigue OPEN, no pisa
     * un conteo escrito mientras tanto).
     */
    private suspend fun cajasQuePudoCerrarOtroAparato(caja: String?): List<String> {
        val conAperturaEnCola = pendientes().filter { it.kind == "OPEN" }.map { it.sessionId }.toSet()
        return dao.getOpenSessions(venueId, caja).map { it.id }
            .filter { runCatching { UUID.fromString(it) }.isFailure && it !in conAperturaEnCola }
    }

    private suspend fun cerrarLasQueCerroOtroAparato(candidatas: List<String>) {
        candidatas.forEach { id ->
            if (dao.marcarCerradaEnOtroAparato(id, System.currentTimeMillis(), NOTA_CERRADA_EN_OTRO_APARATO) > 0) {
                Log.w(TAG, "🔒 La caja $id ya no está abierta en el servidor: se cerró en otro aparato")
            }
        }
    }

    /**
     * Lo que contestó `GET /cash-drawer/current`.
     *
     * 🔴 Son TRES respuestas, no dos, y colapsarlas cuesta dinero: quien reproduce una apertura
     * tiene que distinguir «el servidor DICE que no hay caja abierta» (contradicción con el 409
     * que acaba de dar: hay que avisarle a alguien) de «no se pudo preguntar» (sin red, 5xx,
     * cuerpo ilegible → reintentar). Con un solo `null` las dos se veían iguales, y ésa es
     * exactamente la diferencia entre un aviso rojo falso y perder la apertura para siempre.
     */
    internal sealed interface CajaDelServidor {
        /**
         * El servidor tiene una caja abierta y ya quedó adoptada en Room. [llave] es la `localId` de su
         * evento OPEN si la trae (N1): es lo que decide si esa caja es la de MI apertura o la de otro.
         */
        data class Adoptada(
            val session: CashDrawerSessionEntity,
            val llave: String? = null,
            /** ¿Esa caja es la de MI apertura? Ver [esMiPropiaCaja]. `true` cuando no hay apertura que comparar. */
            val esLaPropia: Boolean = true,
        ) : CajaDelServidor

        /** 2xx legible que dice explícitamente que NO hay caja abierta. */
        data object NoHayNinguna : CajaDelServidor

        /** No se pudo saber: 4xx/5xx, cuerpo vacío o ilegible. */
        data object NoSeSupo : CajaDelServidor

        /** Varias cajas: 404 `CAJA_NO_EXISTE`, esa caja no existe en este negocio. Es definitivo: no se reintenta. */
        data class NoExiste(val mensaje: String) : CajaDelServidor
    }

    /** Codex r14 A4: el número de cada consulta de `/current` y la última aplicada por sucursal y caja (sólo bajo [candadoDelCorte]). */
    private val consultasDeLaCaja = java.util.concurrent.atomic.AtomicLong()
    private val ultimaConsultaAplicada = mutableMapOf<String, Long>()
    private val candadoDelCorte = Mutex()

    /**
     * `GET /cash-drawer/current`, adoptando lo que conteste.
     *
     * Propaga la excepción de red a propósito: `syncFromApi` ya la atrapa y el replay la traduce.
     */
    private suspend fun pedirCajaAbiertaAlServidor(
        opDeLaApertura: PendingDrawerOp? = null,
        /** Codex r17: cajas que la foto tiene que leer sí o sí (las de una fusión descartada). */
        leerTambien: Set<String> = emptySet(),
        esReconsulta: Boolean = false,
        /**
         * Varias cajas (hz:de3ca3e4:D1; vc-r1 #8): la caja por la que se pregunta (null = la principal). Viaja como
         * `?caja=<id|PRINCIPAL>`, así que la respuesta habla de ESA caja aunque el aparato ya esté en otra. Un SERVIDOR sin varias
         * cajas ignora el parámetro y contesta la de la sucursal, que es la principal.
         */
        caja: String? = opDeLaApertura?.cajaId,
    ): CajaDelServidor {
        val request = Request.Builder()
            .url("$baseUrl/current".toHttpUrl().newBuilder().addQueryParameter("caja", caja ?: CAJA_PRINCIPAL).build())
            .get()
            .conSello(selloDeLaPasadaEnCurso()) // D80: dentro de una corrida del replay, con su sesión; fuera, como siempre
            .build()
        val sucursal = venueId
        val numero = consultasDeLaCaja.incrementAndGet()
        val fotoDeAntes = fotoDeLasCopias(listOfNotNull(opDeLaApertura?.sessionId) + leerTambien)

        val (code, body) = withContext(Dispatchers.IO) {
            val response = client.leerConTope(request)
            response.code to (response.body?.string() ?: "")
        }

        if (code == 404 && codigoDeNegocio(body) == CODIGO_CAJA_NO_EXISTE) return CajaDelServidor.NoExiste(mensajeDeRechazo(code, body))
        if (code !in 200..299 || body.isEmpty()) return CajaDelServidor.NoSeSupo
        // 🔴 Codex r14 A4: una respuesta más vieja que la última aplicada (de este negocio) se descarta: reabriría una caja que la
        // nueva cerró o borraría por tipo lo que la nueva importó. Espejo de iOS. El candado ordena la decisión y la fusión.
        return try {
            candadoDelCorte.withLock {
                // I1 (revisión de la Task 13): la guarda es por sucursal Y caja: una respuesta de Barra no vuelve vieja una de la principal.
                val llaveDeLaConsulta = "$sucursal|${caja ?: CAJA_PRINCIPAL}"
                if (numero < (ultimaConsultaAplicada[llaveDeLaConsulta] ?: 0L)) {
                    Log.w(TAG, "⏭️ Respuesta de la caja más vieja que la última aplicada: se descarta")
                    return@withLock CajaDelServidor.NoSeSupo
                }
                ultimaConsultaAplicada[llaveDeLaConsulta] = numero
                // 🔴 hz:ddfcd1d0:D2: la respuesta es de la sucursal que se PIDIÓ. Si el usuario ya cambió de sucursal, no se guarda
                // nada de ella: una caja de A adoptada estando en B quedaba como caja de B.
                if (venueId != sucursal) {
                    Log.w(TAG, "⏭️ La caja llegó cuando la sucursal activa ya era otra: no se adopta")
                    return@withLock CajaDelServidor.NoSeSupo
                }
                leerCajaDelServidor(body, opDeLaApertura, fotoDeAntes, sucursal)
            }
        } catch (e: FusionDescartada) {
            // 🔴 Codex r17: la respuesta alcanzó cajas que la foto no leyó y no se aplicó nada. Se reconsulta UNA vez con esas cajas en la
            // foto; si la reconsulta también se topa con cajas sin leer, queda para la siguiente vuelta normal (sin bucle).
            if (esReconsulta) {
                Log.w(TAG, "⏭️ La reconsulta de la caja también alcanzó cajas sin foto (${e.cajas}): queda para la siguiente vuelta")
                CajaDelServidor.NoSeSupo
            } else {
                Log.w(TAG, "🔁 La respuesta de la caja alcanzó cajas sin foto (${e.cajas}): se descarta y se reconsulta")
                pedirCajaAbiertaAlServidor(opDeLaApertura, leerTambien + e.cajas, esReconsulta = true, caja = caja)
            }
        }
    }

    private suspend fun leerCajaDelServidor(
        body: String,
        opDeLaApertura: PendingDrawerOp?,
        fotoDeAntes: FotoDeLasCopias,
        /** La sucursal para la que se pidió la caja (hz:ddfcd1d0:D2). */
        sucursal: String = venueId,
    ): CajaDelServidor {
        return try {
            val root = json.decodeFromString<JsonObject>(body)
            // Salida A (A1): la foto de `/current` va primero. Vieja o sin guardar ⇒ no se toca Room (ni se cierra ni se adopta nada):
            // otra lectura más nueva ya dijo lo vigente, o el disco no la guardó y se reintenta en la siguiente sincronización. De otra
            // caja (el aparato ya está en otra) no frena: su gaveta se concilia como hoy.
            val foto = fotoDeLaRespuesta(root)
            val resultado = foto?.let { cajaDelAparatoStore?.aplicarFoto(sucursal, it, OrigenDeLaFoto.ACTUAL) }
            if (resultado == ResultadoDeLaFoto.VIEJA || resultado == ResultadoDeLaFoto.SIN_GUARDAR) {
                Log.w(TAG, "⏭️ La foto de /current salió $resultado: no se toca la caja del aparato")
                return CajaDelServidor.NoSeSupo
            }
            val sessionObj = parseSessionEnvelope(root)
            if (sessionObj == null) {
                CajaDelServidor.NoHayNinguna
            } else if (!esDeLaSucursal(sessionObj, sucursal)) {
                Log.w(TAG, "⏭️ La caja que llegó dice ser de otra sucursal que la pedida: no se adopta")
                CajaDelServidor.NoSeSupo
            } else {
                // 🔴 LA IDENTIDAD SE DECIDE ANTES DE TOCAR NADA. La llave del eco ya se leía aquí,
                // pero DESPUÉS de adoptar — y para entonces los eventos y la cola ya se habían
                // mudado a la caja ajena. `esMiPropiaCaja` es la decisión real y tiene que ir
                // primero, o el aviso llega cuando el dinero ya se movió.
                val llave = llaveDelEventoOpen((sessionObj["events"] ?: root["events"]) as? JsonArray)
                // 🔴 Codex apps r3 #2: sin apertura que reproducir (la consulta normal), la llave del eco puede nombrar una apertura
                // MÍA que sigue en la cola —el servidor la creó y se perdió la respuesta—, aunque su caja ya esté CERRADA aquí. Se
                // identifica en TODA la cola y se concilia ésa: si no, se «promovía» la caja local abierta de otra apertura (B) dentro
                // de ésta (A) y B perdía su barrera.
                val apertura = opDeLaApertura
                    ?: llave?.let { eco -> pendientes().firstOrNull { it.kind == "OPEN" && it.localId == eco } }
                val esLaPropia = apertura == null ||
                    esMiPropiaCaja(parseSessionFromApi(sessionObj, sucursal), apertura, deviceName, staffId, llave)
                // Varias cajas: si la sesión no dice su caja, es la que contestó `/current` al lado (`caja.id`); sin eso, la principal.
                val cajaDeLaRespuesta = (root["caja"] as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull
                // Por GET nadie creó nada con mi POST: el alias sólo con la llave igual.
                val mismaApertura = apertura != null && esLaMismaApertura(apertura, llave, creadaPorMiPOST = false)
                // Events live inside the session payload (fallback: top-level).
                val session = adoptServerSession(
                    sessionObj, root["events"]?.jsonArray, apertura?.sessionId, esLaPropia, mismaApertura, llave, fotoDeAntes, sucursal,
                    cajaSiNoLaDice = cajaDeLaRespuesta,
                )
                Log.d(TAG, "✅ Caja del server sincronizada: ${session.id} (¿es mi apertura? $esLaPropia)")
                CajaDelServidor.Adoptada(session, llave, esLaPropia)
            }
        } catch (e: FusionDescartada) {
            throw e
        } catch (e: LecturaSinLlaves) {
            Log.w(TAG, "⏭️ ${e.message}: se conserva lo del aparato hasta la siguiente lectura")
            CajaDelServidor.NoSeSupo
        } catch (e: Exception) {
            Log.e(TAG, "❌ Parse current session error: ${e.message}")
            CajaDelServidor.NoSeSupo
        }
    }

    /** Salida A (S3): la foto de la caja al lado de `data`. `null` = no vino (SERVIDOR viejo) o falló su lectura. */
    private fun fotoDeLaRespuesta(root: JsonObject?): CajaDelAparato? = (root?.get("fotoDeLaCaja") as? JsonObject)
        ?.let { runCatching { json.decodeFromJsonElement(CajaDelAparato.serializer(), it) }.getOrNull() }

    /** Salida A (v4, r3 #2): el n.º que dejó la operación (texto decimal). `null` = no vino o falló su lectura. */
    private fun numeroDeLaOperacion(root: JsonObject?): Long? =
        (root?.get("versionDeLaOperacion") as? JsonPrimitive)?.contentOrNull?.toLongOrNull()

    /**
     * Aplica la foto que trajo una respuesta. `false` = la foto aplicaba y el disco no la guardó: quien la trajo no saca su operación
     * de la cola ni cambia Room. Una foto vieja o de otra caja no frena (v6, r5 #2).
     */
    private suspend fun guardarFotoDe(root: JsonObject?, sucursal: String, origen: OrigenDeLaFoto): Boolean {
        val foto = fotoDeLaRespuesta(root) ?: return true
        return cajaDelAparatoStore?.aplicarFoto(sucursal, foto, origen) != ResultadoDeLaFoto.SIN_GUARDAR
    }

    /**
     * Server envelope is {success, data: session} with the events ARRAY EMBEDDED in
     * the session; accept legacy top-level keys too. `null` = no hay caja abierta.
     */
    private fun parseSessionEnvelope(root: JsonObject): JsonObject? =
        (root["data"] as? JsonObject)
            ?: root["data"]?.let { if (it is kotlinx.serialization.json.JsonNull) null else it.jsonObject }
            ?: root["session"]?.jsonObject

    /**
     * 🔴 LA CAJA ADOPTA EL ID DEL SERVER — el corazón de la reconciliación.
     *
     * Sin red, la sesión NACE LOCAL a propósito: el POS no puede pedirle un id a
     * nadie antes de dejar abrir la caja. Pero cuando el server confirma, la fila
     * local tiene que **promoverse** a su id en vez de quedarse como una segunda
     * caja abierta. Es el mismo patrón que el outbox ya usa con las órdenes
     * (`TableSession.promoteProvisional`, `localOrderId → orderId`), sólo que aquí
     * la promoción vive en Room.
     *
     * Lo que costaba no hacerlo, medido con sqlite3 (2026-08-16): Room terminaba con
     * DOS sesiones OPEN del mismo local y `getOpenSession` devolvía siempre la
     * provisional, así que los movimientos que manda el server —el PAY_OUT del
     * reembolso, entre ellos— caían en la sesión que la pantalla no lee. El server ya
     * restaba bien y en el corte del cajero seguían sobrando los $150.
     *
     * Tres pasos, en este orden:
     *  1. Entra la fila del server. Va primero para que ningún evento quede
     *     apuntando a una sesión que no existe, ni siquiera por un instante.
     *  2. Las provisionales adoptan su id: los eventos se MUDAN con ellas
     *     (`repointEventsFrom`) y la fila vieja desaparece. Un retiro registrado sin
     *     red sigue contando; si no se mudara, el cajón "aparecería" con ese dinero
     *     de más. 🔴 La mudanza está ACOTADA a la ventana de la caja del server (ver
     *     abajo), y sólo se borra la fila provisional si ya no le queda nada.
     *  3. Entran los eventos confirmados. Antes de insertar cada uno se intenta la
     *     FUSIÓN POR LLAVE ([promoteEvent] con el `localId` que ahora manda el
     *     server); después se borran las copias locales de los tipos que el server
     *     escribe por su cuenta (ver [SERVER_OWNED_EVENT_TYPES]).
     *
     * 🔴 **Por qué la mudanza se acota por tiempo.** Antes se llevaba TODOS los
     * eventos de cualquier otra sesión abierta — incluida la caja de un turno
     * anterior que este aparato nunca vio cerrar. El `CASH_SALE` de ayer sí lo
     * borraba la limpieza por tipo, pero el retiro a mano de ayer se colaba al turno
     * de hoy: medido, $5,050.00 donde debía decir $5,130.00, un sobrante inventado
     * del tamaño exacto del retiro de ayer.
     *
     * La cota es `server.openedAt`, y no es un número arbitrario: es la MISMA ventana
     * con la que el server calcula su esperado (`calculateExpectedAmount` suma los
     * eventos colgados de la sesión, y un evento anterior a su apertura no puede
     * estar colgado de ella). Cliente y server quedan atados por construcción.
     *
     * Lo que queda fuera de la ventana NO se borra ni se toca: es dinero que salió de
     * verdad, sigue colgado de su propia caja. No contaminar nunca puede significar
     * destruir.
     *
     * 🔴 **La única excepción a la ventana es la provisional PROPIA** ([sesionLocal]: la
     * caja cuya apertura se está reproduciendo o adoptando). Sus eventos nacieron todos
     * después de tocar «Abrir caja», así que la ventana no los protege de nada — sólo
     * los dejaba fuera cuando el servidor estampaba la hora del REPLAY (F3, 5-sep-2026).
     * Desde N1 el servidor estampa la hora real que le manda el POST, pero la regla no
     * depende de eso: contra un servidor viejo la venta sin red también cuenta.
     */
    private suspend fun adoptServerSession(
        sessionObj: JsonObject,
        fallbackEvents: kotlinx.serialization.json.JsonArray? = null,
        /**
         * La caja LOCAL que se está adoptando, si la hay. 🔴 Va aquí porque la mudanza de la cola
         * y de la fila local tiene que ocurrir **también cuando esa caja ya se cerró en local**
         * (hallazgo I2): antes sólo se promovían las abiertas, así que abrir sin red por la mañana
         * y cerrar sin red por la noche dejaba entrar la caja del servidor como una SEGUNDA caja
         * abierta y vacía —la caja fantasma— con la local duplicada en el historial.
         */
        sesionLocal: String? = null,
        /**
         * 🔴 ¿La caja que el servidor devolvió es LA DE ESTA APERTURA? Lo contesta [esMiPropiaCaja]
         * con la llave del eco (N1), y decide la excepción de la ventana.
         *
         * Antes la excepción se decidía con el ID LOCAL (`provisional.id == sesionLocal`), que sólo
         * dice «esta es la caja cuya apertura estoy reproduciendo» — y por el camino del 409 esa
         * caja es la de OTRO APARATO. Con `desde = 0` se mudaba a ella el retiro que este cajero
         * había hecho antes de que existiera, y el servidor se lo restaba a SU esperado: faltante
         * fabricado. La identidad no se puede inferir del id local; la contesta la llave.
         */
        esLaPropia: Boolean = true,
        /** La caja es la MISMA apertura ([esLaMismaApertura]): sólo entonces se escribe el alias. */
        mismaApertura: Boolean = false,
        /** La llave del evento OPEN de la caja del servidor (el eco, N1), para reconocer MI apertura entre las provisionales. */
        llaveDelServidor: String? = null,
        /** Codex r13 #1 y r14 A1: [fotoDeLasCopias] tomada justo antes de pedir esta respuesta. */
        fotoDeAntes: FotoDeLasCopias = FotoDeLasCopias.VACIA,
        /** hz:ddfcd1d0:D2: la sucursal para la que se pidió esta caja; es la que lleva si el servidor no manda la suya. */
        sucursalPedida: String = venueId,
        /** Varias cajas: la caja de esta sesión si el SERVIDOR no la dice (`cashRegisterId` ausente). Ver [parseSessionFromApi]. */
        cajaSiNoLaDice: String? = null,
    ): CashDrawerSessionEntity = candadoDeLaEntrada.withLock {
        // hz:b258abec:D3 (Codex r7 y r8): una entrada está completa, cola y fila, antes o después de mudar la caja; nunca a la mitad.
        reponerConElCandado()
        enTransaccion {
        // 🔴 Codex final #1: una lectura con `paymentKeysUnavailable` no se adopta (ni la sesión ni sus movimientos), antes de escribir nada.
        if (traeLlavesNoDisponibles(sessionObj)) throw LecturaSinLlaves(sessionObj["id"]?.jsonPrimitive?.contentOrNull)
        // 🔴 Codex r14 A2: la fusión completa de la caja (promover, insertar, retirar) es UNA transacción: otra escritura (la salida de
        // un apartado, un cobro) espera a que termine, así que el borrado no alcanza una venta que no evaluó, la promoción no deja una
        // venta en una caja borrada, y si la app muere a la mitad no quedan la fila del servidor y su copia a la vez.
        val parsed = parseSessionFromApi(sessionObj, sucursalPedida, cajaSiNoLaDice)
        // 🔴 Varias cajas (hz:de3ca3e4:D1): la fusión es de UNA caja, la de esta sesión del SERVIDOR. Una caja local de OTRA caja (la
        // principal y «Barra» abiertas a la vez) nunca se funde, ni se le muda la cola: sólo se consideran las de `parsed.cajaId`, y la
        // caja local de la apertura sólo si es de la misma caja (o ya no existe en Room).
        val cajaDeLaSesion = parsed.cajaId
        val sesionLocal = sesionLocal?.takeIf { id -> dao.getSession(id)?.let { it.cajaId == cajaDeLaSesion } ?: true }
        // 🔴 Codex r3 (hz:ddfcd1d0:D2): TODA la fusión trabaja con la sucursal DE ESTA CAJA, nunca con «la activa». Entre que la
        // respuesta se valida y esta transacción arranca el usuario puede cambiar de sucursal: leyendo aquí la activa, «las cajas
        // abiertas a fundir» eran las de B y la caja abierta de B se fundía en la de A (su retiro se mudaba y B quedaba sin caja).
        val sucursal = parsed.venueId
        // 🔴 Codex r17: si esta fusión alcanza una caja que la foto NO leyó (cerrada al pedir, readoptada mientras viajaba la respuesta) y
        // en esa caja hay una venta local que la respuesta no confirma, no se sabe si esa venta ya estaba o nació durante la petición: la
        // fusión se DESCARTA entera, antes de escribir nada, y quien pidió reconsulta con una foto que sí la lea
        // ([pedirCajaAbiertaAlServidor]). Sólo importa si la respuesta trae ventas (sin ellas no se borra ninguna venta local).
        val alcanzadas = buildSet {
            add(parsed.id)
            sesionLocal?.let(::add)
            if (parsed.status == CashDrawerStatus.OPEN.name && sucursal.isNotEmpty()) addAll(dao.getOpenSessions(sucursal, cajaDeLaSesion).map { it.id })
        }
        val sinFoto = alcanzadas intersect fotoDeAntes.sinLeer
        if (sinFoto.isNotEmpty()) {
            val delServidor = (sessionObj["events"]?.jsonArray ?: fallbackEvents).orEmpty().mapNotNull { it as? JsonObject }
            val traeVentas = delServidor.any { it["type"]?.jsonPrimitive?.contentOrNull == CashDrawerEventType.CASH_SALE.name }
            val confirmadas = delServidor.mapNotNull { it["id"]?.jsonPrimitive?.contentOrNull }.toSet()
            val enDuda = if (!traeVentas) emptySet() else sinFoto.filter { caja ->
                dao.getSessionEvents(caja).any { it.type == CashDrawerEventType.CASH_SALE.name && it.id !in confirmadas }
            }.toSet()
            if (enDuda.isNotEmpty()) throw FusionDescartada(enDuda)
        }
        // 🔴 EL ALIAS VA ANTES DE REAPUNTAR (efectivo sin red en el turno correcto, 21-oct-2026): si el servidor confirmó ESTA
        // apertura, «id local → id del servidor» queda en disco antes de mudar nada, así que un cobro con el id local (también
        // una reserva escrita durante esta adopción) sale con el del servidor aunque la app muera a la mitad. Adoptar la caja de
        // OTRO aparato NUNCA escribe alias: el cobro de A no se puede volver de B (Codex r3 #3). Y `esLaPropia` no basta: sin eco
        // es una heurística; el alias pide la MISMA apertura (Codex apps r1 #3).
        // Salida A (A1): el alias se escribe con `commit()`; si el disco no lo guardó, la adopción no sigue (se deshace la transacción)
        // y se reintenta en la siguiente sincronización.
        if (sesionLocal != null && mismaApertura && sesionLocal != parsed.id && !guardarAliasDeCaja(sesionLocal, parsed.id)) {
            throw AliasNoGuardado(sesionLocal)
        }
        // 🔴 La cola se muda ANTES de mirar nada: así el cierre encolado de la caja local queda
        // nombrando ya a la caja del servidor y la guarda de abajo lo encuentra. Sin esto, un
        // cierre encolado con el id LOCAL no frenaba la adopción y el conteo del cajero se perdía.
        // Si la caja es AJENA se muda sólo lo que ocurrió dentro de su ventana (ver [ventana]).
        if (sesionLocal != null) reapuntarPendientes(sesionLocal, parsed.id, if (esLaPropia) null else parsed.openedAt, mismaApertura)
        // 🔴 Si este aparato ya cerró ESA caja sin red, el server todavía la ve OPEN. Adoptarla
        // como abierta borraría el conteo del cajero (pasó en la Samsung, 27-ago). Se conserva
        // CERRADA con el conteo local; el cierre pendiente se reproduce en el siguiente sync.
        val cierrePendiente = pendientes().firstOrNull { it.kind == "CLOSE" && it.sessionId == parsed.id }
        val server = if (parsed.status == CashDrawerStatus.OPEN.name && cierrePendiente != null) {
            Log.w(TAG, "⏸️ El server aún ve OPEN la caja ${parsed.id}, pero aquí ya se cerró: se conserva el cierre local")
            parsed.copy(
                status = CashDrawerStatus.CLOSED.name,
                closedAt = cierrePendiente.at,
                actualAmountCents = cierrePendiente.amountCents,
                closingNote = cierrePendiente.note,
                closedByStaffId = staffId,
                closedByName = staffName,
            )
        } else parsed
        dao.insertSession(server)

        // Las cajas locales que tienen que MUDARSE a la del servidor: las abiertas de siempre, más
        // —hallazgo I2— la que se está adoptando aunque ya esté CERRADA en local.
        // 🔴 Codex apps r3 #2: si la caja del servidor es MI apertura (la misma, por la llave), otra caja local abierta que tiene su
        // PROPIA apertura en la cola es una apertura posterior (cerré esta y abrí aquélla sin red): no se funde en ésta; espera su
        // turno detrás del cierre. Las de antes del eco, o las de otro aparato, se promueven como siempre.
        // Salida A (v5, r4 #3): y también al ligar una apertura a la gaveta de OTRO aparato. Sólo se muda lo de ESA apertura; otra caja
        // local con su propia apertura en la cola (B) queda intacta, en la cola y en Room, salvo que sea la misma apertura (el eco).
        val conAperturaPropia = pendientes()
            .filter { it.kind == "OPEN" && it.sessionId != sesionLocal && !esLaMismaApertura(it, llaveDelServidor, creadaPorMiPOST = false) }
            .map { it.sessionId }.toSet()
        val aPromover = if (sucursal.isEmpty()) emptyList() else buildList {
            if (server.status == CashDrawerStatus.OPEN.name) {
                addAll(dao.getOpenSessions(sucursal, cajaDeLaSesion).filter { it.id != server.id && it.id !in conAperturaPropia })
            }
            sesionLocal?.takeIf { it != server.id && none { s -> s.id == it } }
                ?.let { id -> dao.getSession(id)?.let { add(it) } }
        }
        if (aPromover.isNotEmpty()) {
            aPromover
                .forEach { provisional ->
                    Log.d(TAG, "⬆️ Promoviendo caja provisional ${provisional.id} → ${server.id}")
                    // 🔴 Codex apps r2 #3: la consulta normal (`/current`, sin apertura que reproducir) también puede devolver MI
                    // caja: el servidor la creó y se perdió la respuesta. Si la apertura encolada de esta provisional tiene la llave
                    // del eco, es la MISMA apertura: el alias va ANTES de reapuntar (si no, sus cobros con el id local suben sin
                    // caja). Comparación estricta: sin eco no hay alias.
                    val suApertura = pendientes().firstOrNull { it.kind == "OPEN" && it.sessionId == provisional.id }
                    val esSuApertura = (provisional.id == sesionLocal && mismaApertura) ||
                        (suApertura != null && esLaMismaApertura(suApertura, llaveDelServidor, creadaPorMiPOST = false))
                    if (esSuApertura && !guardarAliasDeCaja(provisional.id, server.id)) throw AliasNoGuardado(provisional.id)
                    // 🔴 Codex llave r4 #1 (hz:de3ca3e4:D1): una caja con su cierre en la cola (o ya cerrada aquí con su conteo) queda
                    // atada a lo que se contó. Sólo se muda a SU id del servidor (alias); la caja de otra apertura (B) entra como
                    // caja nueva y ésta conserva su cierre pendiente. Si no, el conteo de A salía con el id de B.
                    if (!esSuApertura && idDelServidor(provisional.id) != server.id && tieneCierreAtado(provisional)) {
                        Log.w(TAG, "🔒 La caja ${provisional.id} tiene su cierre pendiente: no se funde con ${server.id}")
                        return@forEach
                    }
                    // 🔴 F3 (medido en la Samsung, 5-sep-2026): la provisional cuya APERTURA se está
                    // reproduciendo (`sesionLocal`) muda TODOS sus eventos — son suyos por construcción:
                    // nacieron después de tocar «Abrir caja», y el servidor los va a recibir todos (los
                    // movimientos por su `sessionId` reapuntado, las ventas por el replay de cobros).
                    // Acotarla a `server.openedAt` dejaba fuera la venta hecha sin red cuando el
                    // servidor estampaba la hora del REPLAY: pantalla en $0 de ventas y el ticket del
                    // corte contradiciéndose. La ventana se conserva para las OTRAS cajas abiertas —la
                    // de un turno anterior que este aparato nunca vio cerrar—, que es para lo que existía.
                    //
                    // 🔴 Y la excepción se decide con la IDENTIDAD, no con el id local: por el
                    // camino del 409 la caja del servidor la abrió OTRO APARATO, y `desde = 0`
                    // le mudaba encima el retiro que este cajero hizo ANTES de que esa caja
                    // existiera. Ver [esLaPropia].
                    val esLaDeEstaApertura = provisional.id == sesionLocal
                    val ajena = esLaDeEstaApertura && !esLaPropia
                    val desde = if (esLaDeEstaApertura && esLaPropia) 0L else server.openedAt
                    // 🔴 hz:fa9f0001:D1 · «la caja la dice la tablet, nunca su reloj» (founder, 8-dic): OTRA caja abierta de este
                    // aparato que el SERVIDOR conoce y que no es esta apertura ni su alias (A: la cerró otro aparato y abrió ésta, B).
                    // No se muda NADA de A, ni la fila ni la cola: lo que la cajera registró en A sube con el id de A y el SERVIDOR lo
                    // pone en el corte de A, normal o «Llegó después del corte», igual que si el envío no hubiera fallado. Antes se
                    // mudaba a B y el SERVIDOR lo sumaba al esperado de la caja siguiente. Aquí sólo se cierra A en el aparato: lo
                    // nuevo ya va a B. Una A que el SERVIDOR no conoce (apertura vieja sin llave, Codex r1 #2) sigue como antes.
                    // Codex r4 #2 y #3: sin nada suyo (sólo su apertura) se va, como antes de D1: su corte firmado lo trae el historial, y
                    // así no queda una tarjeta de A con la hora de B ni dos tarjetas del mismo corte. Con movimientos se queda cerrada.
                    if (!esLaDeEstaApertura && !esSuApertura && idDelServidor(provisional.id) != server.id && laConoceElServidor(provisional.id)) {
                        val suyos = dao.getSessionEvents(provisional.id)
                        if (suyos.all { it.type == CashDrawerEventType.OPEN.name }) {
                            suyos.forEach { dao.deleteEvent(it.id) }
                            dao.deleteSession(provisional.id)
                        } else {
                            dao.updateSession(provisional.copy(status = CashDrawerStatus.CLOSED.name, closedAt = provisional.closedAt ?: server.openedAt))
                        }
                        Log.d(TAG, "🗄️ Caja ${provisional.id} cerrada en otro aparato: conserva sus movimientos; la de ahora es ${server.id}")
                        return@forEach
                    }
                    dao.repointEventsFrom(provisional.id, server.id, desde)
                    // La cola durable nombra a la caja igual que Room, o sus movimientos viajarían
                    // con un id que el servidor no conoce. Ver [reapuntarPendientes].
                    reapuntarPendientes(provisional.id, server.id, if (ajena) desde else null, esSuApertura)
                    val sobrantes = dao.getSessionEvents(provisional.id)
                    // 🔴 Caja FANTASMA (vista dos veces en la Samsung, 27-ago): el OPEN local nace unos ms
                    // ANTES del openedAt del server, queda fuera de la ventana y la provisional se
                    // "conservaba" OPEN para siempre — tras cerrar la caja real, getOpenSession la
                    // devolvía y la pantalla enseñaba una caja abierta con $0 de movimientos. Si sólo
                    // le queda su apertura, se va entera; si le queda dinero real de antes, se conserva
                    // pero CERRADA: una provisional promovida nunca es una caja abierta.
                    if (sobrantes.all { it.type == CashDrawerEventType.OPEN.name }) {
                        sobrantes.forEach { dao.deleteEvent(it.id) }
                        dao.deleteSession(provisional.id)
                    } else {
                        dao.updateSession(
                            provisional.copy(
                                status = CashDrawerStatus.CLOSED.name,
                                closedAt = server.openedAt,
                                closingNote = NOTA_YA_HABIA_OTRA_CAJA,
                            ),
                        )
                        Log.d(TAG, "🗄️ Caja ${provisional.id} conservada CERRADA: tiene movimientos anteriores a esta caja")
                    }
                }
        }

        val eventsArray = sessionObj["events"]?.jsonArray ?: fallbackEvents
        // Las ventas que el server trae POR PRIMERA VEZ: ni una fila mía renombrada, ni
        // una que un sync anterior ya copió. Ver [PendingCashSales.ventasProtegidas].
        val ventasNuevasDelServer = mutableListOf<VentaConfirmadaPorPrimeraVez>()
        var servidorConfirmaVentas = false
        var servidorConfirmaCierre = false
        val confirmedIds = eventsArray.orEmpty().map { eventJson ->
            val obj = eventJson.jsonObject
            val event = parseEventFromApi(obj, server.id, server.venueId)
            // 🔴 Se pregunta ANTES de tocar Room: después de insertar, TODA fila
            // "ya estaba". Es justo la diferencia entre la venta que el server acaba de
            // confirmar y la que trae en cada payload desde hace tres syncs.
            val yaEstaba = dao.getEvent(event.id) != null
            // 🔑 Si el server dice que este evento es el MÍO, mi fila adopta su id
            // ANTES de insertarlo: así queda UNA sola fila y gana el contenido del
            // server. La llave es un hecho, no una inferencia — por eso vence a la
            // ventana de arriba: un movimiento mal archivado en la caja vieja que el
            // server cuenta en la de hoy tiene que venirse, o lo perderíamos.
            // 🔴 D23: la venta que escribe el servidor no se llama como mi copia (`srv-cash-sale:<pago>` contra
            // `idDeLaVentaEnEfectivo(K)`), pero trae la llave K del cobro que la originó: mi copia de ESE cobro adopta su id, también
            // cuando la escribí DESPUÉS de que un refresco ya trajo la venta (F1). Sin llave (el campo no viene, o viene `null`) no se
            // sabe de quién es: se adivina como antes.
            val esVenta = event.type == CashDrawerEventType.CASH_SALE.name
            val llaveDelCobro = obj[CAMPO_LLAVE_DEL_COBRO]?.jsonPrimitive?.contentOrNull?.takeIf { esVenta && it.isNotBlank() }
            val adoptada = promoteEvent(obj["localId"]?.jsonPrimitive?.contentOrNull, event.id) != null ||
                (llaveDelCobro != null && promoteEvent(idDeLaVentaEnEfectivo(llaveDelCobro), event.id) != null)
            if (event.type == CashDrawerEventType.CLOSE.name) servidorConfirmaCierre = true
            if (esVenta) {
                servidorConfirmaVentas = true
                // 🔴 Codex POS r3 #2: la llave del cobro (o «el SERVIDOR dijo que no tiene») viaja en la fila ([parseEventFromApi]) y se lee
                // de ahí: la salida de un apartado y la protección de la cola la consultan en Room, sin mapa aparte ni tope.
                if (!yaEstaba && !adoptada) ventasNuevasDelServer += VentaConfirmadaPorPrimeraVez.de(event)
            }
            // 🔴 Codex POS r4 #1: una certeza de llave nunca se degrada. Si la fila (la mía adoptada o la de una lectura anterior) ya sabía
            // de qué cobro es, y esta lectura viene SIN el campo (al SERVIDOR le falló la consulta de llaves), se conserva lo sabido; sólo
            // un campo presente (con llave o `null`) la cambia.
            // hz:ddb06eb6:D2 (Codex r1 #3): igual con la hora, por su propio campo: un SERVIDOR anterior manda la llave y no la hora. Un `null`
            // sí manda: el SERVIDOR conoce el cobro y descartó la hora del aparato (o no la tiene), así que sale la de llegada.
            val anterior = dao.getEvent(event.id)
            val conSuLlave = if (event.paymentKeyKnown || anterior?.paymentKeyKnown != true) event
            else event.copy(paymentIdempotencyKey = anterior.paymentIdempotencyKey, paymentKeyKnown = true)
            dao.insertEvent(if (obj.containsKey("horaDelCobro")) conSuLlave else conSuLlave.copy(horaDelCobro = anterior?.horaDelCobro))
            event.id
        }

        // Un payload SIN eventos no autoriza a borrar nada: sería el mismo error que
        // pisar la config de impresoras con un refresh fallido. Sólo se limpia cuando
        // el server efectivamente dijo qué eventos tiene.
        //
        // 🔴 Y aun entonces, una venta cuyo cobro SIGUE EN LA COLA no puede venir
        // confirmada: el server todavía no la conoce. Borrarla ahí le desaparecía al
        // cajero dinero que sí está en el cajón, justo al abrir esta pantalla para
        // cerrar su turno. Quién se salva lo decide [PendingCashSales.ventasProtegidas]
        // —lo que el server ya cubre deja de ser candidato; del resto, por orden si la
        // hay y si no por monto— consumiendo cada cobro pendiente UNA sola vez, para
        // que proteger no se convierta en duplicar.
        if (confirmedIds.isNotEmpty()) {
            // Las copias locales de venta que el server NO confirmó: las candidatas a
            // borrarse, y por tanto las únicas que un cobro encolado puede proteger.
            // Se leen DESPUÉS de insertar lo confirmado, así que una fila adoptada por
            // llave ya lleva el id del server y queda fuera por sí sola.
            val confirmados = confirmedIds.toSet()
            val ventasLocales = dao.getSessionEvents(server.id).filter {
                it.type == CashDrawerEventType.CASH_SALE.name && it.id !in confirmados
            }
            dao.deleteUnconfirmedEvents(
                server.id,
                // 🔴 El `CLOSE` local es una copia del que el servidor escribe al cerrar: si el
                // servidor ya trae el suyo, el local sobra (el corte adoptado tras cerrar, o el del
                // historial, lo pintaría dos veces). Si no lo trae, el local es el único registro.
                tiposABorrar(servidorConfirmaVentas) +
                    if (servidorConfirmaCierre) listOf(CashDrawerEventType.CLOSE.name) else emptyList(),
                confirmedIds,
                PendingCashSales.ventasProtegidas(
                    ventasLocales = ventasLocales,
                    // 🔴 La ventana de la caja: un cobro atorado del turno anterior no
                    // puede protegerle una venta a la caja de hoy (ver `sinReproducir`).
                    cobrosSinReproducir = pendingCashSales.sinReproducir(sucursal, ventanaDeLaCaja(sessionObj)),
                    ventasConfirmadasPorPrimeraVez = ventasNuevasDelServer,
                    // Codex r13 #1: una copia se protege si su K sigue vivo AHORA o lo estaba al pedir esta respuesta.
                    paresExactos = paresExactosDe(server.id, ventasLocales) + fotoDeAntes.pares,
                    // Codex r14 A1 y r15 #2: lo que nació mientras viajaba la petición (no estaba en la foto; también en una caja adoptada
                    // o promovida en ese rato): esta respuesta no lo conocía. Sin foto (historial), nada. Codex r17: toda caja que esta
                    // fusión alcanza la leyó la foto (si no, se descartó al empezar), así que «no estaba» quiere decir «nació después».
                    nacidasDuranteLaPeticion = fotoDeAntes.ventas
                        ?.let { antes -> ventasLocales.map { it.id }.filterNot { it in antes }.toSet() }
                        .orEmpty(),
                ).toList(),
            )
        }
        server
        }.also { quitarRechazosQueElServidorTiene(sessionObj, fallbackEvents, it.venueId) }
    }

    /**
     * hz:da5edf63:D1 (visto en la D3): el SERVIDOR sí tenía el movimiento rechazado (se perdió su respuesta y el reenvío dio 403), en la
     * caja o en «Llegó después». Su rechazo sale de la cola: sin esto la tarjeta decía «no cuenta» de algo que sí cuenta, y frenaba el
     * cierre. Va DESPUÉS de guardar la caja: si la app muere en medio, el aviso sigue y la siguiente lectura lo quita (Codex r2 #1).
     */
    private fun quitarRechazosQueElServidorTiene(sesion: JsonObject, otrosEventos: JsonArray?, sucursal: String) {
        val rechazados = pendientesDe(sucursal).filter { it.rechazadaEn != null && (it.kind == "PAY_IN" || it.kind == "PAY_OUT") }
        if (rechazados.isEmpty()) return
        fun llaves(lista: JsonArray?, llave: String, tipo: String) = lista.orEmpty().mapNotNull { it as? JsonObject }
            .map { it[tipo]?.jsonPrimitive?.contentOrNull to it[llave]?.jsonPrimitive?.contentOrNull }
        val confirmados = (llaves(sesion["events"] as? JsonArray ?: otrosEventos, "localId", "type") +
            llaves(sesion["llegoDespues"] as? JsonArray, "llave", "tipo")).toSet()
        rechazados.filter { it.localId != null && (it.kind to it.localId) in confirmados }.forEach { quitar(it, sucursal) }
    }

    private suspend fun <T> enTransaccion(bloque: suspend () -> T): T = try {
        if (database == null) bloque() else database.withTransaction { bloque() }
    } finally {
        avisarCambio()
    }

    /**
     * Rediseño r9: venta del cajón `idDeLaVentaEnEfectivo(K)` → llave `K`, para cada cobro de efectivo puro que todavía puede subir
     * y cuya caja es [caja] (con su id local traducido por el alias de S3). Ver la pasada exacta de [PendingCashSales.ventasProtegidas].
     */
    /**
     * 🔴 Codex r13 #1: la foto, JUSTO ANTES de pedirle una caja al servidor, de las copias `det(K)` de las cajas abiertas del aparato
     * (y de [tambien]) cuyo K sigue vivo. El servidor arma la respuesta con lo que tenía al recibir la petición: si el replay sube K
     * mientras viaja, esa respuesta no trae su reemplazo y no puede borrar su copia. La quita sólo el reclamo del servidor (pasada 0 de
     * [PendingCashSales.ventasProtegidas]). Residuo que no se persigue: si K subió ANTES de pedir y el servidor todavía no posteaba su
     * venta (la escribe después del commit del pago), la copia se va y vuelve con la siguiente lectura.
     */
    private suspend fun fotoDeLasCopias(tambien: Collection<String> = emptyList()): FotoDeLasCopias {
        // Codex r16 #2: sólo las cajas que pueden entrar a una fusión con foto: las abiertas, las que tienen algo en la cola de la caja (un
        // cierre sin red, una apertura) y la de esta operación, con sus alias. El historial confirmado de las cerradas no se carga; de ésas
        // sólo se apunta cuáles no se leyeron. Una caja que nace o se adopta mientras viaja la petición no está en ninguna de las dos
        // listas: sus ventas son nuevas (r15 #2).
        // Varias cajas: la foto lee las abiertas de TODAS las cajas. Leer de más no funde nada; leer de menos haría pasar por «nacida
        // durante la petición» una venta de la caja que contesta cuando el aparato está en otra.
        val locales = (dao.getOpenSessionsDeTodasLasCajas(venueId).map { it.id } + pendientes().map { it.sessionId } + tambien).distinct()
        val alias = aliasDeCajas()
        val cajas = (locales + alias.filter { it.local in locales }.mapNotNull { it.servidor } + alias.filter { it.servidor in locales }.map { it.local }).distinct()
        val ventas = cajas.flatMap { dao.getSessionEvents(it) }.filter { it.type == CashDrawerEventType.CASH_SALE.name }.map { it.id }.toSet()
        val sinLeer = dao.idsDeCajasNoAbiertas(venueId).toSet() - cajas.toSet()
        val pares = if (cajas.isEmpty()) emptyMap() else pendingCashSales.paresExactos(venueId, cajas, ventas)
        return FotoDeLasCopias(pares, ventas, sinLeer)
    }

    /**
     * Codex r13 #1, r14 A1, r15 #2 y r16 #2: lo que había al pedir: las parejas `det(K)` → K vivas, las ventas de las cajas que pueden
     * fusionarse ([ventas]) y las cajas cerradas que NO se leyeron ([sinLeer]). Una venta que no está en [ventas], de una caja que no está en
     * [sinLeer], nació mientras viajaba la petición. [ventas] null = no hubo foto.
     */
    /** Codex r17: una fusión que alcanzó cajas que su foto no leyó ([cajas]); no se aplicó nada. */
    private class FusionDescartada(val cajas: Set<String>) : Exception("La fusión alcanzó cajas sin foto: $cajas")

    /** Salida A (A1): el alias de la caja no quedó en el disco; la adopción no sigue y se reintenta en la siguiente sincronización. */
    private class AliasNoGuardado(caja: String) : Exception("El alias de la caja $caja no se guardó en el disco: no se adopta")

    /**
     * 🔴 Codex final #1: la caja llegó con `paymentKeysUnavailable` (al SERVIDOR le falló la consulta de las llaves). Sin llaves, su venta
     * de un cobro de ESTE aparato cuya respuesta se perdió no se reconoce como la copia local (contaría dos veces), y una venta ajena del
     * mismo importe se podría tomar por la del aparato (omitiría una). Se descarta la lectura ENTERA, como si hubiera fallado: la sesión
     * (estado, fondo, cierre) y sus movimientos se quedan como estaban en el aparato hasta la siguiente lectura buena.
     */
    private class LecturaSinLlaves(caja: String?) : Exception("La caja $caja llegó sin las llaves de sus cobros: no se adopta")

    private class FotoDeLasCopias(val pares: Map<String, String>, val ventas: Set<String>?, val sinLeer: Set<String> = emptySet()) {
        companion object { val VACIA = FotoDeLasCopias(emptyMap(), null) }
    }

    private suspend fun paresExactosDe(caja: String, ventasLocales: List<CashDrawerEventEntity>): Map<String, String> {
        // Codex r11 #2: arranca de las copias locales de ESTA caja; las cajas son la del servidor y las locales con alias a ella (S3).
        val cajas = listOf(caja) + aliasDeCajas().filter { it.servidor == caja }.map { it.local }
        return pendingCashSales.paresExactos(venueId, cajas, ventasLocales.map { it.id }.toSet())
    }

    /**
     * ⬆️ Un movimiento que el cliente escribió y el server confirmó adopta el id
     * real, igual que la sesión.
     *
     * Sin esto, el eco del sync entra como una fila NUEVA (el server le pone su
     * propio cuid) y el mismo retiro de $50 se resta dos veces. La copia local es
     * necesaria —el cajero tiene que ver el movimiento al instante, con o sin red—
     * así que la salida no es dejar de escribirla, es que comparta identidad.
     *
     * Se llama desde DOS lados, y el segundo es el que cierra el agujero:
     *  - **al ESCRIBIR** el movimiento, con el id que devuelve el POST. Sólo alcanza
     *    a lo que esta app escribe estando corriendo.
     *  - **al SINCRONIZAR**, con el `localId` que el server ahora devuelve en cada
     *    evento. Es lo único que alcanza a una fila que ya estaba en Room desde antes
     *    de actualizar la app: la limpieza por tipo excluye `PAY_IN`/`PAY_OUT` a
     *    propósito y la promoción al escribir ya no puede correr para ellas, así que
     *    sin la llave el movimiento heredado se contaba dos veces PARA SIEMPRE.
     *
     * 🔴 Degradación: `localId` nulo o en blanco (server viejo, o fila sin llave) →
     * no hace nada y el comportamiento es idéntico al de antes. La llave mejora la
     * fusión; no es requisito para funcionar.
     */
    private suspend fun promoteEvent(localId: String?, serverId: String?, cuerpo: String? = null): CashDrawerEventEntity? {
        if (localId.isNullOrBlank() || serverId.isNullOrBlank() || serverId == localId) return null
        val local = dao.getEvent(localId) ?: return null
        val promoted = local.copy(id = serverId).let { if (cuerpo == null) it else it.comoLoRegistro(cuerpo) }
        dao.promoverEvento(localId, promoted) // una transacción: nunca dos filas del mismo movimiento
        Log.d(TAG, "⬆️ Movimiento confirmado $localId → $serverId")
        // El papel del retiro sigue a su fila, para que «Reimprimir» lo encuentre con el id nuevo. Nunca tumba la confirmación.
        if (local.type == CashDrawerEventType.PAY_OUT.name || local.type == CashDrawerEventType.PAY_OUT_NO_REGISTRADO.name) {
            runCatching { comprobantes?.ligarAlServidor(local.venueId, localId, serverId) }
                .onFailure { Log.e(TAG, "❌ No se pudo ligar el comprobante del retiro: ${it.message}") }
        }
        return promoted
    }

    /**
     * 🔴 La fila confirmada lleva el importe y el concepto que el SERVIDOR registró, no los del aparato (H11): con la misma llave el
     * servidor devuelve el movimiento que YA tiene, aunque el aparato le mande otro importe. Contar y reimprimir otro número sería
     * mentir. Sin `data` (o sin esos campos) se queda lo del aparato, como antes.
     */
    private fun CashDrawerEventEntity.comoLoRegistro(cuerpo: String): CashDrawerEventEntity = try {
        val data = json.decodeFromString<JsonObject>(cuerpo)["data"] as? JsonObject
        if (data == null) {
            this
        } else {
            copy(
                amountCents = data["amount"]?.jsonPrimitive?.doubleOrNull?.let { (it * 100).roundToInt() }?.takeIf { it > 0 } ?: amountCents,
                note = if (data.containsKey("note")) data["note"]?.jsonPrimitive?.contentOrNull else note,
            )
        }
    } catch (_: Exception) {
        this
    }

    /** El id que el server le puso al evento que acabamos de registrar, si lo mandó. */
    private fun parseEventId(body: String): String? = try {
        val root = json.decodeFromString<JsonObject>(body)
        (root["data"] as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull
            ?: root["event"]?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull
    } catch (_: Exception) {
        null
    }

    /** Cómo estaba el historial del SERVIDOR: cuántas cajas cerradas hay y cuál es la última. `null` si no dice cuántas. */
    private data class HuellaDelHistorial(val total: Int?, val ultima: String?)

    /** El último historial que se guardó ENTERO: de qué sucursal, cómo estaba y a qué hora ([relojMonotonico]). */
    private class HistorialGuardado(val sucursal: String, val huella: HuellaDelHistorial, val a: Long)

    @Volatile
    private var historialGuardado: HistorialGuardado? = null

    private suspend fun syncHistory() {
        val sucursal = venueId
        historialGuardado = null
        historialGuardado = leerHistorial(sucursal)?.takeIf { it.total != null }?.let { HistorialGuardado(sucursal, it, relojMonotonico()) }
    }

    /**
     * hz:054be7fb:D1: con Caja a la vista se bajaban cada 30 s las últimas 20 cajas cerradas con todos sus movimientos. Aquí se pregunta
     * sólo por la última; las 20 se piden si cambió cuántas hay o cuál es la última (se cerró una caja, en éste o en otro aparato), si
     * las de antes no se guardaron enteras, y cada [CADA_CUANTO_EL_HISTORIAL_ENTERO_MS]: lo que llega tarde a una caja más vieja no
     * cambia ninguna de las dos cosas.
     */
    private suspend fun ponerElHistorialAlDia() {
        val sucursal = venueId
        val antes = historialGuardado?.takeIf { it.sucursal == sucursal && relojMonotonico() - it.a < CADA_CUANTO_EL_HISTORIAL_ENTERO_MS }
            ?: return syncHistory()
        // Si no contestó, no se le pide detrás algo más pesado.
        val ahora = leerHistorial(sucursal, soloLaUltima = true) ?: return
        if (ahora != antes.huella) syncHistory()
    }

    /** Lee el historial y lo guarda. `null` si no contestó, no se entendió, algo no se pudo adoptar o la sucursal activa ya es otra. */
    private suspend fun leerHistorial(sucursal: String, soloLaUltima: Boolean = false): HuellaDelHistorial? {
        // 🔴 hz:ddfcd1d0:D2: la sucursal se fija al PEDIR. El historial tarda en llegar, y si el usuario cambia de A a B mientras
        // tanto, una caja de A quedaba guardada como de B (el parser le ponía la sucursal activa al parsear). Impresa después
        // desde B, su corte mezclaba los importes de A con los vales sin cobrar de B.
        val request = Request.Builder()
            .url("${baseUrlDe(sucursal)}/history" + if (soloLaUltima) "?pageSize=1" else "")
            .get()
            .build()

        val (code, body) = withContext(Dispatchers.IO) {
            val response = client.leerConTope(request)
            response.code to (response.body?.string() ?: "")
        }

        if (code in 200..299 && body.isNotEmpty()) {
            // La sucursal activa ya es otra: de esta respuesta no se guarda nada.
            if (venueId != sucursal) {
                Log.w(TAG, "⏭️ El historial llegó cuando la sucursal activa ya era otra: no se guarda")
                return null
            }
            try {
                val root = json.decodeFromString<JsonObject>(body)
                val sessionsArray = root["sessions"]?.jsonArray
                val llegados = mutableMapOf<String, LlegoDespuesGuardado?>()
                var entero = sessionsArray != null
                sessionsArray?.forEach { sessionJson ->
                    val obj = sessionJson.jsonObject
                    // Codex final #1: una caja sin las llaves de sus cobros no se adopta ([LecturaSinLlaves]); las demás, sí.
                    if (traeLlavesNoDisponibles(obj)) {
                        entero = false
                        return@forEach
                    }
                    // Una caja que el servidor dice de OTRA sucursal que la pedida no entra a este historial.
                    if (!esDeLaSucursal(obj, sucursal)) return@forEach
                    // Varias cajas: si el SERVIDOR no dice la caja, la fila conserva la que ya tenía aquí.
                    val cajaLocal = obj["id"]?.jsonPrimitive?.contentOrNull?.let { dao.getSession(it)?.cajaId }
                    val session = parseSessionFromApi(obj, sucursal, cajaLocal)
                    // 🔴 El historial SÍ trae los movimientos de cada caja cerrada, y antes se tiraban:
                    // el corte de una caja cerrada se recalculaba con la copia local —incompleta si un
                    // reembolso o una venta los escribió el servidor, VACÍA si la caja se abrió en otro
                    // aparato— y reimprimirlo repetía el faltante falso para siempre. Sólo se adopta
                    // cuando la lista difiere, para no rehacer 20 cajas en cada visita.
                    val idsDelServidor = (obj["events"] as? JsonArray).orEmpty()
                        .mapNotNull { (it as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull }
                        .toSet()
                    val idsLocales = dao.getSessionEvents(session.id).map { it.id }.toSet()
                    if (idsDelServidor.isNotEmpty() && idsDelServidor != idsLocales) {
                        adoptServerSession(obj, sucursalPedida = sucursal, cajaSiNoLaDice = cajaLocal)
                    } else {
                        dao.insertSession(session)
                        quitarRechazosQueElServidorTiene(obj, null, sucursal)
                    }
                    // Codex llave r3 #2: ya está el corte oficial de esta caja; deja de estar «por confirmar».
                    if (session.status == CashDrawerStatus.CLOSED.name) quitarCortePorVerificar(session.id)
                    // Plan v12 §5 y B9: lo que llegó después de firmarla, y qué movimientos SÍ firmó. Codex v12 clientes r1 #3: sin la
                    // clave (servidor de antes), se borra la marca: el corte vuelve a verse como antes de D1.
                    if (session.status == CashDrawerStatus.CLOSED.name) llegados[session.id] = llegoDespuesDe(obj)
                }
                // Codex v12 clientes r2 B4: el bloque vive mientras viva la fila de su caja (nada de recortes).
                // La última sola no dice nada de las demás: no las saca del historial.
                guardarLlegoDespues(sucursal, llegados, delHistorial = !soloLaUltima)
                Log.d(TAG, "✅ Synced ${sessionsArray?.size ?: 0} history sessions from API")
                if (entero) {
                    return HuellaDelHistorial(
                        total = root["pagination"]?.jsonObject?.get("total")?.jsonPrimitive?.intOrNull,
                        ultima = sessionsArray?.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull,
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "❌ Parse history error: ${e.message}")
            }
        }
        return null
    }

    // MARK: - Open Session

    /**
     * hz:bac4f430:D9: la caja se guarda en el aparato ANTES de tocar la red y [alGuardar] avisa a la pantalla: con WiFi malo seguía
     * 3–30 s diciendo «No hay turno de caja abierto». Sólo si quedó algo de la caja ANTERIOR por subir se manda antes: la hora de
     * apertura de ésta tiene que quedar DESPUÉS de que el servidor firme aquel cierre, o un cobro con tarjeta entra en los dos
     * cortes (Codex D9 r1 #1). Con la cola vacía no se toca la red. hz:ae1ef5f1:D3: se espera [topeDelCierreMs] como mucho; si el SERVIDOR
     * no contesta se abre igual, detrás en la cola (lo mismo que abrir sin red).
     */
    suspend fun openSession(
        startingAmountCents: Int,
        alGuardar: suspend (CashDrawerSessionEntity) -> Unit = {},
    ): CashDrawerSessionEntity {
        if (enNinguna()) throw AperturaEnNinguna()
        if (pendientes().any { it.rechazadaEn == null }) reproducirHasta(relojMonotonico() + topeDelCierreMs)
        val session = abrirSinEsperarAlServidor(startingAmountCents)
        alGuardar(session)

        // 🔴 YA NO SE DISPARA UN POST DIRECTO (hallazgo C1). El disparo inmediato se saltaba la
        // cola, así que la apertura de la caja NUEVA salía antes que el cierre no aterrizado de la
        // ANTERIOR: el servidor ligaba las dos y el arqueo de la vieja quedaba firmado con el
        // dinero de la nueva. Se reproduce la cola, que es FIFO y se DETIENE en lo que no confirme.
        // Esta apertura es la última de la cola, así que sale al final — o no sale, que es lo correcto.
        //
        // 🔴 Sin `ademas` (P3-4): la apertura ya está en la cola (si el disco hubiera fallado no llegaríamos aquí), y volver a
        // inyectarla podía mandarla DOS veces si el replay del sincronizador la confirmaba mientras tanto (F2).
        val adoptada = reproducirPendientes().adoptadas[session.id]
        return adoptada
            ?: dao.getSession(session.id)
            // 🔴 El replay del sincronizador pudo confirmar ESTA MISMA apertura mientras tanto y
            // mudar la caja al id del servidor: la fila local ya no existe con su id viejo. La caja
            // abierta del venue ES ésa. Sin este eslabón se devolvería la caja provisional, con un
            // id y una hora que el servidor ya no usa — el mismo síntoma de F2, sin el POST de más.
            ?: cajaAbierta(session.venueId, session.cajaId)
            ?: session
    }

    /**
     * 🔴 vc-r3-final #5 (hz:de3ca3e4:D1): abrir desde la hoja de un COBRO (y primer paso de [openSession]). «Ninguna» no tiene gaveta:
     * abrir ahí mandaba el OPEN sin caja y el SERVIDOR abría la PRINCIPAL sin que este aparato la viera.
     * Guarda la caja y su apertura en el aparato (cola primero) y regresa sin tocar la red: con el SERVIDOR colgado el cliente ya no espera para pagar. La subida va aparte, por la cola
     * ([sincronizarCajonPrimero]), y la barrera de siempre manda la apertura antes que la venta. Lo pendiente de una caja ANTERIOR
     * tampoco se espera aquí: sigue en la cola, delante de esta apertura (el mismo estado que abrir sin red).
     */
    suspend fun abrirSinEsperarAlServidor(startingAmountCents: Int): CashDrawerSessionEntity {
        if (enNinguna()) throw AperturaEnNinguna()
        return guardarApertura(startingAmountCents)
    }

    /** La caja nueva y su apertura, guardadas en el aparato (la cola antes que la fila). No toca la red. */
    private suspend fun guardarApertura(startingAmountCents: Int): CashDrawerSessionEntity {
        val session = CashDrawerSessionEntity(
            id = UUID.randomUUID().toString(),
            venueId = venueId,
            deviceName = deviceName,
            openedByStaffId = staffId,
            openedByName = staffName,
            openedAt = System.currentTimeMillis(),
            startingAmountCents = startingAmountCents,
            status = CashDrawerStatus.OPEN.name,
            // Varias cajas: la caja en la que está el aparato al abrir; queda en la fila y en la apertura encolada.
            cajaId = cajaActual(),
        )
        // Record OPEN event
        val event = CashDrawerEventEntity(
            id = UUID.randomUUID().toString(),
            sessionId = session.id,
            venueId = venueId,
            type = CashDrawerEventType.OPEN.name,
            amountCents = startingAmountCents,
            note = null,
            staffId = staffId,
            staffName = staffName,
            createdAt = System.currentTimeMillis(),
        )
        // 🔴 LA INTENCIÓN DE ABRIR SE PERSISTE **ANTES** DE TOCAR LA RED (Task 8b, 4-sep).
        //
        // Antes se disparaba UN POST y nada más: si el proceso moría entre el toque y la
        // respuesta —o simplemente no había red— el aparato se quedaba con su caja local y el
        // servidor sin ninguna, así que los cobros del día nacían con `shiftId = null` y quedaban
        // FUERA de todo turno. Encolar en el `catch` habría sido tarde: el `catch` no corre si el
        // proceso ya murió. Ahora la apertura entra a la MISMA cola durable que los ingresos, los
        // retiros y el cierre, y se reproduce en cada sync y al entrar a Caja.
        val op = PendingDrawerOp(
            "OPEN", session.id, startingAmountCents, null, event.id, System.currentTimeMillis(), cajaId = session.cajaId, autor = session.openedByStaffId,
            firma = firmaDe(session.openedByStaffId),
        )
        // 🔴 Task 16 (Codex r2 #7): la COLA se escribe ANTES que la fila. Si el disco no guardó la apertura, no hay caja local: una fila
        // sin su OPEN encolado era una caja que el servidor nunca iba a conocer y sus cobros salían sin turno. La cajera ve «No se pudo
        // guardar la apertura. Intenta de nuevo.» y nada quedó a medias. Bajo [candadoDeLaEntrada], con el que el replay lee la cola: nadie
        // reproduce el OPEN antes de que exista su fila, y no se espera a una corrida colgada en la red (hz:ae1ef5f1:D3).
        candadoDeLaEntrada.withLock {
            if (!runCatching { encolar(op) }.getOrDefault(false)) {
                runCatching { quitar(op) }
                Log.e(TAG, "❌ La apertura no quedó en la cola del aparato: no se abre la caja")
                throw AperturaNoGuardada()
            }
            try {
                dao.insertSession(session)
                dao.insertEvent(event)
            } catch (e: Exception) {
                runCatching { quitar(op) }
                runCatching { dao.deleteSession(session.id) }
                Log.e(TAG, "❌ La fila de la apertura no se guardó: se quita de la cola — ${e.message}")
                throw AperturaNoGuardada()
            }
            Log.d(TAG, "✅ Session opened locally: ${session.id}, starting: $startingAmountCents")
            // 🔴 La caja nace LOCAL y así queda anotada, ANTES de la red (efectivo sin red en el turno correcto): un cobro suyo nunca
            // viaja con un id que el servidor no conoce. Cuando el servidor confirme ESTA apertura, la anotación se vuelve el alias.
            // A2: con la llave de su `OPEN`, que es con la que viajan sus cobros mientras el servidor no la confirme. Si el disco no la
            // guarda, el cobro la toma de la apertura en la cola ([cajaDelCobroParaElServidor]). Mientras esa apertura siga en la cola,
            // la puerta la da por abierta ([sesionVigenteDeLaCaja]).
            guardarAliasDeCaja(session.id, null, apertura = op.localId)
        }
        return session
    }

    /** Lo que pasó con UNA apertura. `ligada = true` ⇒ el servidor NO creó mi caja: adopté la suya. */
    internal sealed interface ResultadoDeLaApertura {
        data class Adoptada(
            val session: CashDrawerSessionEntity,
            val ligada: Boolean,
            /**
             * 🔴 `false` = la caja adoptada la abrió OTRO APARATO. Lo de ESTA caja no puede viajar
             * con el id de aquélla, así que el replay ni la renombra ni levanta su barrera.
             */
            val esLaPropia: Boolean = true,
            /** Salida A: el acuse no trajo número ni foto; después de sacarla de la cola se pide `/current`. */
            val pedirLaFoto: Boolean = false,
        ) : ResultadoDeLaApertura
        /**
         * 🔴 [llegoALaRed] es lo que la ronda 3 añadió, y es dinero: sólo un intento que LLEGÓ al
         * servidor arranca el reloj del tope y activa el backoff. Lo contesta la función pura
         * [intentoLlegoALaRed] sobre el desenlace del propio intento — nunca un monitor global,
         * que es la bandera que el interceptor apaga durante este mismo POST (R2-P2-1).
         */
        data class Reintentar(val llegoALaRed: Boolean) : ResultadoDeLaApertura
        data object Rechazada : ResultadoDeLaApertura
    }

    /**
     * 🔴 La hora REAL de la apertura, para el `openedAt` del POST: la de la fila local de la caja (el
     * reloj del aparato al tocar «Abrir caja») y, si esa fila ya no existe —promovida y borrada tras
     * una respuesta perdida—, la hora en que se encoló, que son los mismos milisegundos con unos ms
     * de diferencia. NUNCA `now`: `now` es la hora del replay, que es justo el defecto (F3).
     */
    private suspend fun horaDeLaApertura(op: PendingDrawerOp): Long = dao.getSession(op.sessionId)?.openedAt ?: op.at

    /**
     * Manda UNA apertura al servidor y traduce su respuesta con el contrato real
     * ([clasificarApertura]). Es la MISMA función para `openSession` y para el replay.
     */
    private suspend fun enviarApertura(op: PendingDrawerOp): ResultadoDeLaApertura {
        var fotoDeAntes = FotoDeLasCopias.VACIA
        val (code, body) = try {
            val requestBody = json.encodeToString(
                OpenDrawerRequest.serializer(),
                OpenDrawerRequest(
                    startingAmount = op.amountCents / 100.0,
                    deviceName = deviceName,
                    localId = op.localId,
                    openedAt = java.time.Instant.ofEpochMilli(horaDeLaApertura(op)).toString(),
                    cajaId = op.cajaId,
                    staffId = autorParaElServidor(op.autor),
                    firmaDelAutor = op.firma,
                ),
            ).toRequestBody("application/json".toMediaType())
            val request = Request.Builder().url("$baseUrl/open").post(requestBody).conSello(selloDeLaPasadaEnCurso()).build()
            fotoDeAntes = fotoDeLasCopias(listOf(op.sessionId))
            withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }
        } catch (e: Exception) {
            // 🔴 El desenlace lo decide la EXCEPCIÓN, no una bandera (R2-P2-1). Un `UnknownHost`
            // con el WiFi apagado no cuenta; un timeout de socket sí, porque hubo ruta.
            val llegoALaRed = intentoLlegoALaRed(DesenlaceDelIntento.Fallo(e))
            Log.e(TAG, "❌ API open session error (llegoALaRed=$llegoALaRed): ${e.message}")
            return ResultadoDeLaApertura.Reintentar(llegoALaRed)
        }

        return when (clasificarApertura(code, codigoDeNegocio(body), leerCajaCreada(body))) {
            DesenlaceDeLaApertura.CREADA -> {
                Log.d(TAG, "✅ El servidor creó la caja de esta apertura")
                adoptarDelCuerpo(op, body, ligada = false, fotoDeAntes) ?: preguntarPorLaCajaDelServidor(op)
            }
            // 🔴 El servidor LIGÓ: la caja que devuelve NO es la que se pidió abrir. Se adopta —el
            // dinero está donde debe— pero con aviso, porque el fondo tecleado no quedó registrado.
            DesenlaceDeLaApertura.LIGADA -> {
                Log.w(TAG, "🔗 El servidor ligó esta apertura a una caja que ya estaba abierta")
                adoptarDelCuerpo(op, body, ligada = true, fotoDeAntes) ?: preguntarPorLaCajaDelServidor(op)
            }
            DesenlaceDeLaApertura.PREGUNTAR_POR_LA_SUYA -> {
                Log.w(TAG, "🔁 El servidor ya tiene un turno de caja abierto ($code): se adopta el suyo")
                preguntarPorLaCajaDelServidor(op)
            }
            DesenlaceDeLaApertura.REINTENTAR -> {
                Log.w(TAG, "🔁 Apertura sin confirmar ($code); sigue en cola — $body")
                // Hubo código HTTP ⇒ el servidor contestó. Cuenta para el tope y para el backoff
                // aunque ese código sea un 500 — que es justo el caso que R2-P2-1 dejaba inerte.
                ResultadoDeLaApertura.Reintentar(intentoLlegoALaRed(DesenlaceDelIntento.Respondio(code)))
            }
            // 🔴 Se MARCA, no se borra (hallazgo I4): la caja existe en el aparato y su cierre no
            // puede mandarse. El aviso trae «Reintentar», nunca «Ya lo vi».
            DesenlaceDeLaApertura.RECHAZADA -> {
                Log.e(TAG, "🛑 Apertura RECHAZADA por el server ($code) — $body")
                marcarRechazada(op, mensajeDeRechazo(code, body))
                ResultadoDeLaApertura.Rechazada
            }
        }
    }

    /** Adopta la caja que vino en el cuerpo del `POST /open`. `null` = cuerpo ilegible. */
    private suspend fun adoptarDelCuerpo(op: PendingDrawerOp, body: String, ligada: Boolean, fotoDeAntes: FotoDeLasCopias): ResultadoDeLaApertura? {
        val llave = leerLlaveDeLaApertura(body)
        // 🔴 `CREADA` es mía por definición: el servidor dice que la creó a partir de MI POST, así
        // que no se le pregunta a la heurística —un `deviceName` que el servidor normalice distinto
        // devolvería `false` y tiraría por la ventana la venta hecha sin red (F3)—. `LIGADA` sí:
        // ahí la caja PUEDE ser la de otro aparato, y es el mismo defecto que el 409.
        val esLaPropia = !ligada || (
            parseSessionEnvelopeSeguro(body)
                ?.let { esMiPropiaCaja(parseSessionFromApi(it), op, deviceName, staffId, llave) } ?: true
            )
        val mismaApertura = esLaMismaApertura(op, llave, creadaPorMiPOST = !ligada)
        val raiz = runCatching { json.decodeFromString<JsonObject>(body) }.getOrNull()
        // Salida A (A1, v4 r3 #3): la foto (o, sin foto, «confirmada, n.º N») queda en el disco ANTES de tocar Room. Si no se guardó, no
        // se adopta: la apertura sigue en la cola y la siguiente corrida la manda otra vez con su llave (el SERVIDOR contesta lo mismo).
        val sucursal = venueId
        if (!guardarFotoDe(raiz, sucursal, OrigenDeLaFoto.ACUSE)) return ResultadoDeLaApertura.Reintentar(llegoALaRed = true)
        val sinFoto = raiz != null && fotoDeLaRespuesta(raiz) == null
        val gaveta = raiz?.let(::parseSessionEnvelope)?.get("id")?.jsonPrimitive?.contentOrNull
        if (sinFoto && gaveta != null && cajaDelAparatoStore?.anotarAperturaSinFoto(sucursal, gaveta, numeroDeLaOperacion(raiz)) == false) {
            return ResultadoDeLaApertura.Reintentar(llegoALaRed = true)
        }
        val session = try {
            raiz?.let(::parseSessionEnvelope)
                ?.let {
                    adoptServerSession(
                        it, sesionLocal = op.sessionId, esLaPropia = esLaPropia, mismaApertura = mismaApertura, llaveDelServidor = llave,
                        fotoDeAntes = fotoDeAntes, cajaSiNoLaDice = op.cajaId,
                    )
                }
        } catch (e: Exception) {
            Log.e(TAG, "❌ Parse open session error: ${e.message}")
            null
        } ?: return null
        if (ligada) anotarAdopcion(op, session, llave)
        // (v6, r5, extremadamente raro) Un SERVIDOR nuevo sin número ni foto (un reintento, o falló su lectura; trae la llave en null):
        // al terminar la corrida se pide `/current`. Un SERVIDOR viejo no trae la llave: como hoy, sin consulta de más.
        val pedirLaFoto = sinFoto && raiz?.containsKey("versionDeLaOperacion") == true && numeroDeLaOperacion(raiz) == null
        return ResultadoDeLaApertura.Adoptada(session, ligada, esLaPropia, pedirLaFoto = pedirLaFoto)
    }

    /** El sobre de la sesión de un cuerpo, sin propagar la excepción: `null` = ilegible. */
    private fun parseSessionEnvelopeSeguro(body: String): JsonObject? = try {
        parseSessionEnvelope(json.decodeFromString<JsonObject>(body))
    } catch (_: Exception) {
        null
    }

    /**
     * `GET /cash-drawer/current` y adopción de lo que conteste. Es la salida del 409
     * `CASH_SHIFT_ALREADY_OPEN`.
     *
     * 🔴 Un 2xx que dice que NO hay caja abierta es la única forma de RECHAZO aquí, y es una
     * contradicción real (el servidor acaba de decir que ya hay un turno abierto y ahora dice que
     * no): se marca para que alguien lo vea, nunca se borra en silencio. Todo lo demás —sin red,
     * 5xx, un cuerpo ilegible— es REINTENTAR: no sabemos nada y perder la apertura sería peor.
     */
    private suspend fun preguntarPorLaCajaDelServidor(op: PendingDrawerOp): ResultadoDeLaApertura {
        val respuesta = try {
            pedirCajaAbiertaAlServidor(opDeLaApertura = op)
        } catch (e: Exception) {
            // 🔴 `llegoALaRed = true` sin mirar la excepción, y es correcto: aquí sólo se llega
            // DESPUÉS de que `POST /open` devolviera un código HTTP (201 ilegible o 409). El
            // servidor ya contestó una vez; que el `GET /current` de después tropiece no lo
            // desmiente.
            Log.e(TAG, "❌ No se pudo consultar la caja del server: ${e.message}")
            return ResultadoDeLaApertura.Reintentar(llegoALaRed = true)
        }
        return when (respuesta) {
            // Varias cajas (vc-r1 #8): se preguntó por la caja DE ESTA APERTURA. Si lo que llegó es de otra caja, no es su turno: la
            // apertura se queda en la cola (nunca se da por adoptada con la sesión de otra caja, o se perdería).
            is CajaDelServidor.Adoptada -> if (respuesta.session.cajaId != op.cajaId) {
                Log.w(TAG, "⏭️ /current contestó la caja ${respuesta.session.cajaId} y la apertura es de ${op.cajaId}: se reintenta")
                ResultadoDeLaApertura.Reintentar(llegoALaRed = true)
            } else {
                anotarAdopcion(op, respuesta.session, respuesta.llave)
                ResultadoDeLaApertura.Adoptada(respuesta.session, ligada = true, esLaPropia = respuesta.esLaPropia)
            }
            // 🔴 REINTENTAR, no rechazo (hallazgo I3). «El servidor dijo que ya había un turno y su
            // /current no trae ninguno» es casi siempre una carrera benigna —otro aparato cerró
            // entre mi 409 y mi GET— y marcarla congelaba la caja para siempre, con el dinero ya
            // dentro del cajón. Quedarse atorado es ruidoso y se arregla; perder la apertura no.
            CajaDelServidor.NoHayNinguna -> {
                Log.w(TAG, "🔁 El server dijo que el turno ya estaba abierto y su /current no trae ninguno: se reintenta")
                ResultadoDeLaApertura.Reintentar(llegoALaRed = true)
            }
            CajaDelServidor.NoSeSupo -> ResultadoDeLaApertura.Reintentar(llegoALaRed = true)
            // Varias cajas: la caja de esta apertura ya no existe. Reintentar sería para siempre: se marca rechazada por el mismo camino
            // que un rechazo del SERVIDOR (queda visible, no se borra y no es barrera de la cola).
            is CajaDelServidor.NoExiste -> {
                Log.e(TAG, "🛑 La caja ${op.cajaId} de esta apertura ya no existe en el negocio: ${respuesta.mensaje}")
                marcarRechazada(op, respuesta.mensaje)
                ResultadoDeLaApertura.Rechazada
            }
        }
    }

    // MARK: - Events

    private class QuienYDonde(val staffId: String, val nombre: String, val caja: String?, val sinCaja: Boolean, val sucursal: String)

    /**
     * Quién y dónde se hace un movimiento de efectivo, leído UNA vez, antes de cualquier espera (H6, Codex r1 #7), y de un golpe: bajo el
     * candado de [SecureStorage] (entrar, salir y cambiar de sucursal son `@Synchronized` ahí), así que nadie entra ni sale a media
     * lectura. Por pedazos, una salida en ese instante dejaba el movimiento sin autor, en otra caja o en una cola sin sucursal
     * (hz:66afeac5:D6, Codex r4 a r6). Si ya no hay nadie adentro, la sucursal viene vacía y no hay caja abierta que encontrar. La caja del
     * aparato también se lee una sola vez: la cambia el sondeo, fuera de este candado (Codex r7).
     */
    private fun quienYDonde(): QuienYDonde = synchronized(secureStorage) {
        val aparato = cajaDelAparato()
        QuienYDonde(staffId, staffName, aparato?.takeUnless { it.ninguna }?.id, aparato?.ninguna == true, venueId)
    }

    /**
     * 🔴 hz:b258abec:D3: una entrada de efectivo (y un retiro, hz:ae1ef5f1:D1) está en la cola Y en Room, o nadie más la ve a medias. Lo
     * toman quien la guarda, quien lee la cola para mandarla y quien muda la caja ([adoptServerSession]); nunca se espera a la red con él
     * (a diferencia de [candadoDelReplay]).
     * Orden: este candado, la transacción de Room y al final [candadoDeLaCola].
     */
    private val candadoDeLaEntrada = Mutex()

    /**
     * hz:fa9f0001:D2 (dirección A, Astra): las entradas (`sucursal|localId`) cuyo primer envío sigue en curso, también mientras el PIN del
     * gerente espera. Sólo cambia bajo [candadoDeLaEntrada], el mismo con que el replay lee la cola: el replay se DETIENE en una de éstas
     * (barrera FIFO, nada de lo posterior pasa), así que un «no» del SERVIDOR al primer envío se deshace sin que otro envío de la misma
     * entrada haya podido registrarla. Vive en memoria: si la app muere, la operación sigue en la cola y la sube el replay.
     * hz:ae1ef5f1:D1: los retiros también ([addPayOut]); donde aquí dice «entrada» vale para los dos.
     */
    private val entradasEnVuelo = mutableSetOf<String>()
    private fun claveDeLaEntrada(sucursal: String, op: PendingDrawerOp) = "$sucursal|${op.localId}"
    /** Un replay se detuvo en una entrada en vuelo; al soltarla se avisa para que la cola siga ([alSoltarUnaEntrada]). */
    @Volatile private var colaDetenidaPorUnaEntrada = false
    /** hz:fa9f0001:D2: una entrada soltó la cola que la esperaba; lo escucha `PaymentSyncService`, que pide la pasada. */
    @Volatile var alSoltarUnaEntrada: (() -> Unit)? = null
    /** hz:fa9f0001:D4: cambió la cola del cajón (p. ej. la hora de la apertura); lo escucha `PaymentSyncService`. */
    @Volatile var alCambiarLaCola: (() -> Unit)? = null

    /**
     * hz:fa9f0001:D2: el primer envío no usa el reintento escondido de OkHttp ante una conexión rota: ese reintento puede repetir un
     * envío ya registrado (con el PIN del gerente ya gastado) y su 403 haría creer que no se registró. Sin él, ese caso sale sin respuesta
     * (la entrada se queda y la sube el replay con su llave). Si el cliente no se deja copiar (pruebas), se usa tal cual.
     */
    private val clienteDeLaEntrada: OkHttpClient by lazy {
        // `this@…`: a secas, aquí `client` sería el del constructor, que le cree a cualquiera ([soloDeAvoqado]).
        val cliente = this@CashDrawerRepository.client
        runCatching { cliente.newBuilder().retryOnConnectionFailure(false).build() }.getOrDefault(cliente)
    }

    /**
     * Una entrada de efectivo: operación en la cola → fila en Room → [alGuardar] → POST.
     *
     * 🔴 hz:b258abec:D3: [alGuardar] corre en cuanto quedó en el aparato, ANTES de la red: con el SERVIDOR colgado la lista seguía igual
     * hasta 37 s y la cajera la registraba otra vez.
     *
     * 🔴 La cola va PRIMERO, como en la apertura: si el proceso muere antes de la fila, la entrada sube igual y al abrir se repone en la
     * lista ([reponerEntradasEncoladas]). Al revés quedaba una fila contada en el cajón que no subía nunca. El hueco no era de
     * milisegundos: en WINDOWS, con el archivo ocupado, guardar la cola reintenta varios segundos.
     *
     * Lanza [EntradaNoRegistrada] si no salió en Caja: «Intenta de nuevo» sólo si no quedó nada; con la operación en la cola, repetirla la
     * duplicaría y el mensaje lo dice.
     */
    suspend fun addPayIn(amountCents: Int, note: String?, alGuardar: suspend () -> Unit = {}): CashDrawerEventEntity {
        val aqui = quienYDonde()
        val sucursal = aqui.sucursal
        val quien = aqui.staffId
        val guardada = withContext(NonCancellable) {
            candadoDeLaEntrada.withLock {
                val session = (if (aqui.sinCaja) null else cajaAbierta(sucursal, aqui.caja))
                    ?: throw EntradaNoRegistrada("No se registró la entrada: no hay una caja abierta.")
                val event = CashDrawerEventEntity(
                    id = UUID.randomUUID().toString(),
                    sessionId = session.id,
                    venueId = sucursal,
                    type = CashDrawerEventType.PAY_IN.name,
                    amountCents = amountCents,
                    note = note,
                    staffId = quien,
                    staffName = aqui.nombre,
                    createdAt = System.currentTimeMillis(),
                )
                // La fila local nace provisional y adopta el id del server si éste confirma.
                val instante = instanteMonotonicoAhora()
                val op = PendingDrawerOp(
                    "PAY_IN", session.id, amountCents, note, event.id, event.createdAt,
                    arranque = instante.arranque, atMonotonico = instante.ms, autor = quien, firma = firmaDe(quien), sinFila = true,
                )
                guardarEntrada(event, op, sucursal).also { if (it.sePuedeMandar) entradasEnVuelo += claveDeLaEntrada(sucursal, it.op) }
            }
        }
        val (event, op) = guardada
        Log.d(TAG, "✅ Pay-in recorded locally: $amountCents")
        if (!guardada.sePuedeMandar) { alGuardar(); return event } // la manda el replay, cuando le quite la marca
        try {
            alGuardar()
            return when (val respuesta = fireApiPayIn(amountCents, note, event.id, op.sessionId, quien, op.firma, sucursal)) {
                is RespuestaDeLaEntrada.Confirmada -> { quitar(op, sucursal); respuesta.event }
                // hz:fa9f0001:D2: un «no» del SERVIDOR con la cajera enfrente (p. ej. sin permiso, tras cancelar el PIN del gerente) se
                // deshace como el retiro (H9): la entrada sale de Caja y la cajera ve por qué. Antes se quedaba sumada al esperado y,
                // tras «Ya lo vi», el corte del aparato esperaba ese dinero de más. Nadie más la mandó: el replay se detiene en ella
                // ([entradasEnVuelo]). Codex r1 #3: si el disco no guardó la marca del rechazo, se queda como antes del arreglo.
                is RespuestaDeLaEntrada.Rechazada -> {
                    // Codex r3 #4: si la caja ya se cerró en el aparato mientras viajaba (su corte local la sumó), se queda como antes: aviso.
                    val deshecha = withContext(NonCancellable) {
                        pendientesDe(sucursal).any { mismaOperacion(it, op) } && cajaAbiertaEnElAparato(op, sucursal) &&
                            deshacerRechazo(op, null, respuesta.motivo, sucursal, exigirLaMarca = true)
                    }
                    if (!deshecha) return dao.getEvent(event.id) ?: event
                    throw EntradaNoRegistrada("No se registró la entrada: ${respuesta.motivo}")
                }
                RespuestaDeLaEntrada.SinConfirmar -> event
            }
        } finally {
            withContext(NonCancellable) { soltarLaEntrada(sucursal, op) }
        }
    }

    /** Codex r3 #4: la caja de la entrada sigue abierta en el aparato (no se ha hecho su corte local). */
    private suspend fun cajaAbiertaEnElAparato(op: PendingDrawerOp, sucursal: String): Boolean {
        val leida = pendientesDe(sucursal).firstOrNull { mismaOperacion(it, op) } ?: op
        val caja = (listOf(idDelServidor(leida.sessionId, sucursal), leida.sessionId) + idsRelacionados(leida.sessionId))
            .firstNotNullOfOrNull { dao.getSession(it) }
        return caja?.status == CashDrawerStatus.OPEN.name
    }

    /** hz:fa9f0001:D2: la entrada deja de estar en vuelo; si un replay se detuvo en ella, se pide que la cola siga. */
    private suspend fun soltarLaEntrada(sucursal: String, op: PendingDrawerOp) {
        val despertar = candadoDeLaEntrada.withLock {
            entradasEnVuelo -= claveDeLaEntrada(sucursal, op)
            (colaDetenidaPorUnaEntrada && entradasEnVuelo.isEmpty()).also { if (it) colaDetenidaPorUnaEntrada = false }
        }
        if (despertar) alSoltarUnaEntrada?.invoke()
    }

    /** Lo que contestó el SERVIDOR al primer envío de una entrada, clasificado como en el replay ([clasificarRespuestaDelServer]). */
    private sealed interface RespuestaDeLaEntrada {
        data class Confirmada(val event: CashDrawerEventEntity) : RespuestaDeLaEntrada
        data class Rechazada(val motivo: String) : RespuestaDeLaEntrada
        /** Sin red, 5xx, 404, 409 de cierre en proceso: se queda en la cola y el replay la manda con la misma llave. */
        data object SinConfirmar : RespuestaDeLaEntrada
    }

    /** Una entrada ya en el aparato. Con la marca [PendingDrawerOp.sinFila] todavía puesta no se manda nunca ([reponerEntradasEncoladas]). */
    private data class EntradaGuardada(val event: CashDrawerEventEntity, val op: PendingDrawerOp, val sePuedeMandar: Boolean)

    /** La entrada en el aparato, bajo [candadoDeLaEntrada]: su operación (con el id con que viaja su caja), su fila y la marca quitada. */
    private suspend fun guardarEntrada(event: CashDrawerEventEntity, op: PendingDrawerOp, sucursal: String): EntradaGuardada {
        val noSeGuardo = "No se pudo guardar la entrada en el aparato. Intenta de nuevo."
        if (!runCatching { encolar(op, sucursal) }.getOrDefault(false)) throw EntradaNoRegistrada(noSeGuardo)
        return try {
            val vigente = ponerFila(op, event, sucursal)
            EntradaGuardada(event, op.copy(sessionId = vigente), marcarConFila(op, sucursal))
        } catch (e: Exception) {
            Log.e(TAG, "❌ La fila de la entrada no se guardó: ${e.message}")
            // La fila antes que la cola: si una de las dos no se puede quitar, la operación sigue con su marca y la entrada se repone.
            val seDeshizo = runCatching { dao.deleteEvent(event.id) }.isSuccess && quitar(op, sucursal)
            throw EntradaNoRegistrada(
                if (seDeshizo) noSeGuardo else "La entrada quedó guardada para subir, pero todavía no se puede mostrar. No la registres otra vez.",
            )
        }
    }

    /** La fila de esta entrada ya está en Caja. `false` = el disco no lo guardó: no se manda, y la siguiente pasada vuelve a quitar la marca. */
    private fun marcarConFila(op: PendingDrawerOp, sucursal: String): Boolean = synchronized(candadoDeLaCola) {
        guardarPendientes(pendientesDe(sucursal).map { if (mismaOperacion(it, op)) it.copy(sinFila = false) else it }, sucursal)
    }

    /**
     * Las entradas encoladas con [PendingDrawerOp.sinFila] (el proceso murió antes de guardar su fila, o la base no la aceptó, ver
     * [addPayIn]) vuelven a Caja, como los cierres ([cerrarEnLocalLoEncolado]). Toma [candadoDeLaEntrada]: la que se está guardando ahora
     * no se toca. `false` = alguna sigue sin su fila (la base no la aceptó).
     *
     * 🔴 Una operación con la marca NUNCA se ha mandado (ni el primer POST ni el replay la mandan): el servidor no la pudo confirmar ni
     * cambiarle el id a su fila, así que buscarla por su llave local es exacto y reponerla no la cuenta dos veces (Codex r4 #1 y #2).
     */
    internal suspend fun reponerEntradasEncoladas(): Boolean = candadoDeLaEntrada.withLock { reponerConElCandado() }

    private suspend fun reponerConElCandado(): Boolean {
        val sucursal = venueId
        var todas = true
        for (op in pendientesDe(sucursal)) {
            val id = op.localId?.takeIf { op.sinFila } ?: continue
            val fila = CashDrawerEventEntity(
                id = id,
                sessionId = op.sessionId,
                venueId = sucursal,
                type = op.kind,
                amountCents = op.amountCents,
                note = op.note,
                staffId = op.autor ?: staffId,
                staffName = if (op.autor == null || op.autor == staffId) staffName else "",
                createdAt = op.at,
            )
            runCatching { ponerFila(op, fila, sucursal) }
                .onSuccess { marcarConFila(op, sucursal) }
                .onFailure { todas = false; Log.e(TAG, "❌ No se repuso la entrada $id: ${it.message}") }
        }
        // hz:da5edf63:D1: lo rechazado cuyo renglón todavía cuenta (la app murió antes de apartarlo, o el rechazo es de una versión anterior).
        for (op in pendientesDe(sucursal)) if (op.rechazadaEn != null && !apartarNoRegistrado(op)) todas = false
        return todas
    }

    /**
     * hz:da5edf63:D1: lo que el SERVIDOR rechazó deja de contar en Caja. Su renglón se queda a la vista como «no registrado» (el efectivo
     * pudo moverse de verdad), con un tipo que ninguna suma lee. Antes seguía sumando hasta el cierre, y el corte salía con otra cifra.
     *
     * Va DESPUÉS de la marca en la cola: sin ella la operación sigue viva y va a subir. Si el SERVIDOR sí la tenía, su evento trae el
     * mismo `localId` y [adoptServerSession] lo vuelve a contar. `false` = la base no lo guardó.
     */
    private suspend fun apartarNoRegistrado(op: PendingDrawerOp): Boolean {
        val id = op.localId ?: return true
        val tipo = when (op.kind) {
            CashDrawerEventType.PAY_IN.name -> CashDrawerEventType.PAY_IN_NO_REGISTRADA
            CashDrawerEventType.PAY_OUT.name -> CashDrawerEventType.PAY_OUT_NO_REGISTRADO
            else -> return true
        }
        return runCatching {
            if (dao.getEvent(id)?.type != op.kind) return true
            enTransaccion {
                val fila = dao.getEvent(id)?.takeIf { it.type == op.kind } ?: return@enTransaccion
                dao.insertEvent(fila.copy(type = tipo.name))
                // Se cerró AQUÍ y su cierre no ha subido: la diferencia guardada contaba este movimiento. Se borra, como al sincronizar; el
                // detalle la calcula y el SERVIDOR la firma. Su corte ya firmado (sin el renglón local del cierre) no se toca.
                val caja = dao.getSession(fila.sessionId) ?: return@enTransaccion
                val ids = idsRelacionados(caja.id)
                val cierre = pendientes().firstOrNull { it.kind == "CLOSE" && it.sessionId in ids }?.localId
                if (cierre != null && dao.getEvent(cierre) != null) dao.updateSession(caja.copy(overShortCents = null))
            }
            true
        }.getOrElse { Log.e(TAG, "❌ No se pudo apartar el movimiento rechazado $id: ${it.message}"); false }
    }

    /**
     * La fila de una entrada encolada, en la caja que hoy tiene su operación: la del servidor si ya está en el aparato, si no la
     * provisional. Devuelve el id con que viaja.
     *
     * 🔴 En UNA transacción, como la adopción ([adoptServerSession]), y con la operación releída adentro: ligarse a la caja de otro aparato
     * muda las filas y la cola y NO deja alias, así que sólo la cola dice a dónde se fue (Codex r5 #1, r6 #1 y r7 #1).
     */
    private suspend fun ponerFila(leida: PendingDrawerOp, nueva: CashDrawerEventEntity, sucursal: String): String = enTransaccion {
        val op = pendientesDe(sucursal).firstOrNull { mismaOperacion(it, leida) } ?: leida
        val vigente = idDelServidor(op.sessionId, sucursal)
        val caja = (listOf(vigente) + idsRelacionados(op.sessionId)).firstNotNullOfOrNull { dao.getSession(it) }?.id ?: op.sessionId
        val fila = dao.getEvent(nueva.id)
        if (fila?.sessionId != caja) dao.insertEvent((fila ?: nueva).copy(sessionId = caja))
        vigente
    }

    private suspend fun fireApiPayIn(
        amountCents: Int, note: String?, localEventId: String, sessionId: String, autor: String?, firma: String?, sucursal: String,
    ): RespuestaDeLaEntrada {
        try {
            val dollars = amountCents / 100.0
            val requestBody = json.encodeToString(
                PayInRequest.serializer(),
                // La llave es el id con el que la fila YA quedó en Room, no uno nuevo.
                PayInRequest(
                    amount = dollars, note = note, localId = localEventId, sessionId = sessionId, staffId = autorParaElServidor(autor), firmaDelAutor = firma,
                ),
            ).toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("${baseUrlDe(sucursal)}/pay-in")
                .post(requestBody)
                .build()

            // Codex r3 #1: si la respuesta viene de un reenvío (el del PIN del gerente o uno de OkHttp tras un 503 con `Retry-After`), un
            // envío anterior pudo quedar registrado y su «no» ya no prueba que no se registró: no se deshace.
            val (code, body, deReenvio) = withContext(Dispatchers.IO) {
                clienteDeLaEntrada.newCall(request).execute().use { r ->
                    Triple(
                        r.code, r.body?.string() ?: "",
                        // Codex r4 #3: el 401 que renovó la sesión no cuenta (pasó antes de ejecutar la operación).
                        generateSequence(r.priorResponse) { it.priorResponse }.any { it.code != 401 && it.code != 407 } || r.header(com.avoqado.pos.core.data.network.ForbiddenInterceptor.CON_AUTORIZACION_HEADER) != null ||
                            r.request.header(com.avoqado.pos.core.data.network.ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER) != null,
                    )
                }
            }

            when (clasificarRespuestaDelServer("PAY_IN", code, codigoDeNegocio(body))) {
                DestinoDeLaOperacion.CONFIRMADA -> {
                    Log.d(TAG, "✅ API pay-in success")
                    // Si no se pudo adoptar su id, el servidor ya la tiene: sigue en la cola y el replay recibe el 200 de lo ya registrado.
                    return promoteEvent(localEventId, parseEventId(body), body)?.let { RespuestaDeLaEntrada.Confirmada(it) }
                        ?: RespuestaDeLaEntrada.SinConfirmar
                }
                // Codex r1 #1: sólo un «no» del SERVIDOR (su JSON) la deshace; un 403 de una página de un proxy no es de Avoqado y sigue en la cola.
                DestinoDeLaOperacion.RECHAZADA -> if (!deReenvio && esRechazoDeAvoqado(code, body)) {
                    Log.e(TAG, "🛑 Pay-in rechazado al momento ($code): se deshace — $body")
                    return RespuestaDeLaEntrada.Rechazada(mensajeDeRechazo(code, body))
                } else {
                    Log.e(TAG, "❌ Pay-in $code sin respuesta de Avoqado (¿proxy?): sigue en la cola — ${body.take(200)}")
                }
                else -> Log.e(TAG, "❌ API pay-in failed: $code - $body")
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ API pay-in error: ${e.message}")
        }
        return RespuestaDeLaEntrada.SinConfirmar
    }

    /**
     * hz:ae1ef5f1:D1: lo más que espera la cajera desde «Confirmar» a que el SERVIDOR conteste su retiro, contando guardarlo y cualquier
     * turno. Al vencer, el retiro ya está en la cola y la pantalla lo dice; lo sube el replay con la misma llave y la misma autorización.
     *
     * 8 s: un envío con 3 s ± 1 de demora tarda 3–4 s y cabe dos veces. Sólo se pasa con la sesión vencida Y esa red (401, renovar,
     * repetir: 9–12 s), y ahí lo único que cambia es el aviso: «falta sincronizarlo» en vez de confirmado.
     */
    internal var topeDelRetiroMs = 8_000L

    /**
     * Un retiro de efectivo, con o sin la autorización de un gerente, por el camino de siempre.
     *
     * 🔴 El orden es el contrato: fila en Room → [comprobante] en disco → operación en la cola (con su [autorizacion]) → POST (H7).
     * El papel existe ANTES de publicar la operación: si la app muere después de la cola, el retiro sube solo y su papel sale al volver
     * a Caja como REIMPRESIÓN. Si muere entre el papel y la cola, queda la ventana ya aceptada de r3 #5 (fila sin cola) y el papel
     * sale igual como REIMPRESIÓN. Si el papel o la cola no se pueden guardar, se deshace y no se manda nada: nunca un `Hecho` sin una
     * operación durable que lo suba.
     *
     * 🔴 La sucursal (y con ella la URL y la cola) se fija al EMPEZAR y es la de toda la operación (H6): si la persona cambia de
     * sucursal a media operación, el retiro sigue siendo de donde se hizo.
     *
     * 🔴 Se guarda bajo [candadoDeLaEntrada] y se manda sin candado, «en vuelo» ([entradasEnVuelo], hz:ae1ef5f1:D1): el replay se detiene en
     * ella mientras aquí todavía se puede deshacer, así que nunca la manda dos veces a la vez ni deja pasar un cierre (H8). Antes corría
     * todo bajo [candadoDelReplay]: con el SERVIDOR colgado eran sus 30 s, más los del replay que lo tuviera, antes de guardar nada.
     *
     * 🔴 La cajera espera [topeDelRetiroMs] como mucho: sin respuesta sale `Hecho` sin confirmar y la operación sigue en la cola. Un «no» que
     * llegue después lo recibe el replay, que la aparta como «no registrado» con su aviso ([apartarRechazada]).
     *
     * La respuesta inmediata se clasifica con [clasificarRespuestaDelServer], igual que en el replay: confirmada → sale de la cola (si
     * eso falla, sigue confirmada: el servidor ya lo tiene, H11); rechazo definitivo (403/400/422 y el 409 genérico) → se deshace,
     * porque el cajero está ahí y el retiro no se hizo ([deshacerRechazo], H9); lo demás (sin red, 5xx, 404, el 409 de cierre en
     * proceso) → se queda en la cola y el replay lo manda con el mismo token. El servidor contesta 200 a un retiro que ya tiene, así
     * que reenviarlo nunca lo duplica.
     *
     * 🔴 Todo corre `NonCancellable`: si se cierra la pantalla (se cancela la corrutina) con la respuesta en camino, el rechazo
     * igual se deshace y la confirmación igual sale de la cola. El POST ya salió; cortarlo a la mitad sólo dejaría las piezas sueltas.
     *
     * [localId] lo genera quien pide el PIN: la autorización se ata a `llaveDelRetiro(localId, amountCents)`.
     */
    suspend fun addPayOut(
        amountCents: Int,
        note: String?,
        localId: String = UUID.randomUUID().toString(),
        autorizacion: String? = null,
        comprobante: ComprobanteDeRetiro? = null,
    ): ResultadoDelRetiro = withContext(NonCancellable) {
        val vence = relojMonotonico() + topeDelRetiroMs
        val aqui = quienYDonde()
        val sucursal = aqui.sucursal
        val quien = aqui.staffId
        val nombre = aqui.nombre
        val (event, op) = candadoDeLaEntrada.withLock {
            val session = (if (aqui.sinCaja) null else cajaAbierta(sucursal, aqui.caja)) ?: return@withContext ResultadoDelRetiro.Rechazado("No hay una caja abierta.")
            val event = CashDrawerEventEntity(
                id = localId,
                sessionId = session.id,
                venueId = sucursal,
                type = CashDrawerEventType.PAY_OUT.name,
                amountCents = amountCents,
                note = note,
                staffId = quien,
                staffName = nombre,
                createdAt = System.currentTimeMillis(),
            )
            dao.insertEvent(event)
            Log.d(TAG, "✅ Pay-out recorded locally: $amountCents")

            // 1. El papel, ANTES de publicar la operación (H7). Sin él, un retiro que se cayera a media red se quedaría sin papel.
            if (comprobante != null && comprobantes != null) {
                try {
                    comprobantes.anotar(comprobante)
                } catch (e: Exception) {
                    Log.e(TAG, "❌ No se pudo anotar el comprobante del retiro: ${e.message}")
                    runCatching { dao.deleteEvent(event.id) }.onFailure { Log.e(TAG, "❌ No se pudo borrar la fila del retiro: ${it.message}") }
                    return@withContext ResultadoDelRetiro.Rechazado(NO_SE_GUARDO_EL_RETIRO)
                }
            }

            // 2. La operación. La fila local nace provisional y adopta el id del server si éste confirma.
            val instante = instanteMonotonicoAhora()
            val op = PendingDrawerOp(
                // La MISMA hora que la fila (hz:fa9f0001:D1, Codex r1 #3): al adoptar otra caja, Room y la cola se parten con
                // esa hora; con dos lecturas del reloj, una caja abierta entre ellas dejaba la fila en A y el envío en B.
                "PAY_OUT", session.id, amountCents, note, event.id, event.createdAt, autorizacion = autorizacion,
                arranque = instante.arranque, atMonotonico = instante.ms, autor = quien, firma = firmaDe(quien),
            )
            if (!runCatching { encolar(op, sucursal) }.getOrDefault(false)) {
                Log.e(TAG, "❌ El retiro no quedó en la cola del aparato: se deshace y no se manda")
                if (comprobante != null) runCatching { comprobantes?.quitar(comprobante.venueId, comprobante.localId) }
                    .onFailure { Log.e(TAG, "❌ No se pudo quitar el comprobante: ${it.message}") }
                runCatching { dao.deleteEvent(event.id) }.onFailure { Log.e(TAG, "❌ No se pudo borrar la fila del retiro: ${it.message}") }
                runCatching { quitar(op, sucursal) }
                return@withContext ResultadoDelRetiro.Rechazado(NO_SE_GUARDO_EL_RETIRO)
            }
            entradasEnVuelo += claveDeLaEntrada(sucursal, op)
            event to op
        }

        try {
            // 3. El POST, a la sucursal de este retiro, con lo que quede del tope. `leerCancelable`: renovar la sesión o un DNS mudo tampoco lo
            // pasan. En IO: el plazo corre en su reloj, no detrás de lo que esté dibujando la pantalla.
            val respuesta = try {
                withContext(Dispatchers.IO) {
                    withTimeoutOrNull(vence - relojMonotonico()) { client.leerCancelable(peticionDelMovimiento(op, event.id, sucursal)) }
                }
            } catch (e: Exception) {
                Log.e(TAG, "❌ API pay-out error: ${e.message}")
                null
            }
            val (code, body) = respuesta ?: return@withContext ResultadoDelRetiro.Hecho(event, autorizadoPor = null, confirmado = false)
            when (clasificarRespuestaDelServer("PAY_OUT", code, codigoDeNegocio(body))) {
                DestinoDeLaOperacion.CONFIRMADA -> {
                    val evento = try {
                        promoteEvent(event.id, parseEventId(body), body) ?: event
                    } catch (e: Exception) {
                        // El servidor ya lo tiene; la operación se queda y el replay recibe el 200 de lo ya registrado.
                        Log.e(TAG, "❌ Pay-out confirmado, pero no se pudo adoptar su id: ${e.message}")
                        return@withContext ResultadoDelRetiro.Hecho(event, autorizadoPor = null, confirmado = false)
                    }
                    // Tras el 2xx el retiro ESTÁ registrado: limpiar la cola es mantenimiento y su error nunca cambia el resultado
                    // (H11). Si la operación se queda, el replay recibe el 200 de lo ya registrado y la quita.
                    runCatching { quitar(op, sucursal) }.onFailure { Log.e(TAG, "❌ Pay-out confirmado, pero no salió de la cola: ${it.message}") }
                    Log.d(TAG, "✅ API pay-out success")
                    ResultadoDelRetiro.Hecho(evento, autorizadoPor(body), confirmado = true)
                }
                DestinoDeLaOperacion.RECHAZADA -> {
                    Log.e(TAG, "🛑 Pay-out rechazado al momento ($code): se deshace — $body")
                    val mensaje = mensajeDeRechazo(code, body)
                    // Como la entrada: si su caja se cerró en el aparato mientras viajaba, el corte local ya lo contó y no se borra.
                    if (cajaAbiertaEnElAparato(op, sucursal)) {
                        deshacerRechazo(op, comprobante, mensaje, sucursal)
                    } else {
                        runCatching { apartarRechazada(op, event.id, mensaje, sucursal) }
                    }
                    ResultadoDelRetiro.Rechazado(mensaje)
                }
                // YA_CERRADA sólo sale de un CIERRE; aquí nunca llega, y si llegara lo conservador es seguir en la cola.
                DestinoDeLaOperacion.REINTENTAR, DestinoDeLaOperacion.YA_CERRADA -> {
                    Log.w(TAG, "🔁 Pay-out sin confirmar ($code); sigue en cola — $body")
                    ResultadoDelRetiro.Hecho(event, autorizadoPor = null, confirmado = false)
                }
            }
        } finally {
            soltarLaEntrada(sucursal, op)
        }
    }

    /**
     * Un «no» que ya no se puede deshacer (llegó por el replay, o la caja ya se cerró aquí): la marca, el renglón como «no registrado» y, si
     * es un retiro, su papel, en ese orden (H9): el que se quedó porque la impresora falló (H10) no puede salir después como REIMPRESIÓN.
     */
    private suspend fun apartarRechazada(op: PendingDrawerOp, localId: String, motivo: String, sucursal: String = venueId) {
        if (marcarRechazada(op, motivo, sucursal)) apartarNoRegistrado(op)
        if (op.kind == "PAY_OUT") {
            runCatching { comprobantes?.quitar(sucursal, localId) }
                .onFailure { Log.e(TAG, "❌ No se pudo quitar el papel del retiro rechazado (la marca lo protege): ${it.message}") }
        }
    }

    /**
     * Deshace un retiro que el servidor rechazó al momento (H9). Nunca lanza: el retiro termina en `Rechazado` pase lo que pase.
     *  1. PRIMERO la marca del rechazo en la cola (durable): mientras exista, la recuperación de Caja NO imprime su papel
     *     ([retirosRechazados]). Si no se puede escribir, se sigue igual: el papel se quita en el paso 2 y el replay, que recibirá el
     *     mismo rechazo, la marca después.
     *  2. El papel, 3. la fila, 4. la operación. Si uno falla, se para ahí: lo que queda (fila y operación MARCADA) es el mismo estado
     *     de un rechazo del replay, que el cajero ve en Caja. Nunca una fila contada sin su aviso, ni un papel sin su marca.
     * La cola vive fuera de Room: no hay transacción que abarque las cuatro. Corre bajo el `NonCancellable` de [addPayOut].
     */
    private suspend fun deshacerRechazo(
        op: PendingDrawerOp,
        comprobante: ComprobanteDeRetiro?,
        motivo: String,
        sucursal: String,
        exigirLaMarca: Boolean = false,
    ): Boolean {
        val marcada = runCatching { marcarRechazada(op, motivo, sucursal) }
            .onFailure { Log.e(TAG, "❌ No se pudo marcar el retiro rechazado: ${it.message}") }.getOrDefault(false)
        // hz:fa9f0001:D2 (Codex r1 #3): la entrada exige la marca en disco antes de borrar su fila (`marcarRechazada` devuelve false, no
        // lanza): sin ella, una operación viva sin fila subiría después sin que Caja la contara. El retiro sigue como siempre (Codex r2 #3):
        // quitar su papel y su fila es lo que evita que se reimprima.
        if (exigirLaMarca && !marcada) { Log.e(TAG, "❌ La marca del rechazo no quedó en el disco: la entrada no se deshace"); return false }
        if (comprobante != null) {
            runCatching { comprobantes?.quitar(comprobante.venueId, comprobante.localId) }
                .onFailure { Log.e(TAG, "❌ No se pudo quitar el papel del retiro rechazado (la marca lo protege): ${it.message}"); return false }
        }
        runCatching { op.localId?.let { dao.deleteEvent(it) } }
            .onFailure { Log.e(TAG, "❌ No se pudo borrar la fila del retiro rechazado: ${it.message}"); return false }
        // Si la cola no se guarda, queda marcada como rechazada: no sube y el aviso la enseña. La fila ya no está: deshecha.
        runCatching { quitar(op, sucursal) }.onFailure { Log.e(TAG, "❌ No se pudo sacar de la cola el retiro rechazado: ${it.message}") }
        return true
    }

    /** Quién autorizó, según el servidor (`authorizedBy.name`, hermano de `data`). null si no vino o no hubo autorizador. */
    private fun autorizadoPor(body: String): String? = try {
        (json.decodeFromString<JsonObject>(body)["authorizedBy"] as? JsonObject)
            ?.get("name")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    /**
     * La petición de un ingreso o retiro, la misma para el primer POST y para el replay.
     *
     * 🔴 TODO `PAY_OUT` (primer POST y replay, con o sin autorización) lleva la marca de error local: sin ella, un 403 abriría el
     * teclado global de [ForbiddenInterceptor], que sólo puede dar un token suelto —y `/pay-out` nunca lo acepta (el servidor siempre
     * pide la llave del retiro)—: gastaría un intento del PIN del gerente y saltaría encima de cualquier pantalla. El rechazo lo enseña
     * la pantalla del retiro ([ResultadoDelRetiro.Rechazado]) o el aviso de Caja (el replay lo marca). Sólo el que trae
     * [PendingDrawerOp.autorizacion] lleva el token del gerente. El PAY_IN sale como siempre.
     */
    private fun peticionDelMovimiento(op: PendingDrawerOp, localId: String, sucursal: String = venueId, esReenvio: Boolean = false): Request {
        val dollars = op.amountCents / 100.0
        // Encargo 921513: sólo el REENVÍO de la cola manda la hora real (y cuánto esperó). El primer POST, no: el SERVIDOR pone la llegada.
        val entonces = op.arranque?.let { a -> op.atMonotonico?.let { InstanteMonotonico(a, it) } }
        val hora = if (esReenvio) horaDelMovimientoParaElServidor(op.at, entonces, instanteMonotonicoAhora()) else null
        val (path, body) = if (op.kind == "PAY_IN") {
            "pay-in" to json.encodeToString(
                PayInRequest.serializer(),
                PayInRequest(
                    amount = dollars, note = op.note, localId = localId, sessionId = op.sessionId, createdAt = hora?.createdAt, edadMs = hora?.edadMs,
                    staffId = autorParaElServidor(op.autor), firmaDelAutor = op.firma,
                ),
            )
        } else {
            "pay-out" to json.encodeToString(
                PayOutRequest.serializer(),
                PayOutRequest(
                    amount = dollars, note = op.note, localId = localId, sessionId = op.sessionId, createdAt = hora?.createdAt, edadMs = hora?.edadMs,
                    staffId = autorParaElServidor(op.autor), firmaDelAutor = op.firma,
                ),
            )
        }
        return Request.Builder().url("${baseUrlDe(sucursal)}/$path").post(body.toRequestBody("application/json".toMediaType())).apply {
            if (op.kind == "PAY_OUT") {
                header(ForbiddenInterceptor.LOCAL_ERROR_HEADER, "true")
                op.autorizacion?.let { header(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER, it) }
            }
        }.build()
    }

    /**
     * Ingresos, retiros, aperturas y cierres de [venueId] que la cola todavía puede mandar. Lo cuentan las guardas de cerrar sesión
     * y de cambiar de usuario (Codex r3 #12): el replay usa la sesión vigente, así que relevar encima mandaría el retiro de una
     * persona a nombre de otra. No cuenta lo rechazado ni lo que espera a una apertura RECHAZADA: eso no sube hasta que el cajero
     * lo resuelva en Caja («Ya lo vi» / «Reintentar»), y contarlo bloquearía cerrar sesión para siempre. Lo que espera a una
     * apertura sólo pendiente sí cuenta.
     */
    /**
     * Los retiros de [venueId] que el servidor rechazó (su operación sigue MARCADA en la cola). La recuperación del papel al entrar a
     * Caja no imprime el comprobante de uno de éstos: el retiro no se hizo (H9).
     */
    fun retirosRechazados(venueId: String): Set<String> =
        pendientesDe(venueId).filter { it.kind == "PAY_OUT" && it.rechazadaEn != null }.mapNotNull { it.localId }.toSet()

    fun movimientosSinSubir(venueId: String): Int = contarSinSubir(pendientesDe(venueId))

    /** hz:45c542ef:D4: ¿todavía va a salir algo de la caja que hizo [staffId]? */
    fun faltaSubirDe(venueId: String, staffId: String): Boolean = sinSubir(pendientesDe(venueId)).any { it.autor == staffId }

    private fun contarSinSubir(cola: List<PendingDrawerOp>): Int = sinSubir(cola).size

    private fun sinSubir(cola: List<PendingDrawerOp>): List<PendingDrawerOp> {
        val aperturasRechazadas = cola.filter { it.kind == "OPEN" && it.rechazadaEn != null }.map { it.sessionId }.toSet()
        return cola.filter { it.rechazadaEn == null && it.sessionId !in aperturasRechazadas }
    }

    private val _movimientosPorSubir = MutableStateFlow(0)

    /**
     * D40: lo mismo que [movimientosSinSubir] para la sucursal de la sesión, como flujo: suma en la banda «N por sincronizar»
     * (`AppState.offlinePendingCount`). Antes la banda no contaba el cajón y la cajera creía que su ingreso, su retiro o su cierre
     * sin red ya no estaban pendientes. Se recuenta con cada escritura de la cola y al cambiar la sesión ([recontarMovimientosPorSubir]).
     */
    val movimientosPorSubir: StateFlow<Int> = _movimientosPorSubir.asStateFlow()

    /**
     * `AppState` la llama al cambiar la sesión (arrancar, entrar, salir, cambiar de sucursal). Bajo el candado de la cola (Codex D40 r1
     * #1): leer y publicar no se puede intercalar con una escritura, o un recuento viejo pisaría al bueno. Si la cola no se puede leer,
     * se queda el número anterior (r1 #2): una lectura fallida no es una cola vacía, y contar nunca tumba la escritura que lo pidió.
     */
    fun recontarMovimientosPorSubir() = synchronized(candadoDeLaCola) {
        _movimientosPorSubir.value = try {
            val sucursal = venueId
            if (sucursal.isBlank()) {
                0
            } else {
                contarSinSubir(
                    secureStorage.pendingDrawerOpsJson(sucursal)
                        ?.let { json.decodeFromString(ListSerializer(PendingDrawerOp.serializer()), it) } ?: emptyList(),
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo contar la cola del cajón para la banda: ${e.message}")
            _movimientosPorSubir.value
        }
    }

    /**
     * La venta en efectivo que el cajero acaba de cobrar, PROVISIONAL en Room.
     *
     * 🔴 El dueño de este movimiento es el SERVER: lo crea al cobrar
     * (`shared/cashDrawerPosting.postCashSaleToDrawer`) y el endpoint
     * `/cash-drawer/sync` descarta a propósito el que empuja el cliente. Esta fila
     * existe sólo para que la pantalla no se quede muda entre el cobro y el
     * siguiente sync —con o sin red— y desaparece en cuanto llega la confirmada, vía
     * [SERVER_OWNED_EVENT_TYPES]. Si no desapareciera, la MISMA venta sumaría dos
     * veces y el cajón inventaría un sobrante.
     */
    suspend fun addCashSale(
        amountCents: Int,
        orderId: String?,
        venueId: String? = null,
        staffId: String? = null,
        staffName: String? = null,
        /**
         * 🔴 D2 v7, ronda final (B): la llave del cobro. El id del movimiento se DERIVA de ella ([idDeLaVentaEnEfectivo]) y la
         * escritura es «si no existe» (`INSERT OR IGNORE`): reintentarla nunca escribe dos. null = como antes (id al azar).
         * Desde el rediseño r9 este camino es sólo el de los cobros SIN apartado de efectivo puro (canales sin reserva, «Ya pagó
         * de otra forma», tipos del catálogo); la venta de un apartado la anota su salida de `EN_VUELO` (`SalidaDelApartado`).
         */
        llaveDelCobro: String? = null,
        /** Redondeo de efectivo: la parte de [amountCents] que es ajuste de caja (con signo); [amountCents] ya la incluye. */
        roundingCents: Int = 0,
        /**
         * 🔴 vc-r3-final #6: la caja del aparato con que EMPEZÓ el cobro (`PRINCIPAL`, `NINGUNA` o el id), la misma que viajó en el pago.
         * La venta se anota en la gaveta de ESA caja, nunca en la de hoy: si el DUEÑO cambió el aparato a media venta, un cobro sin caja
         * sumaba a la principal. null = el aparato no la conocía: la de hoy, como antes.
         */
        cajaDelCobro: String? = null,
    ): CashDrawerEventEntity? {
        val capturedVenueId = venueId ?: this.venueId
        val capturedStaffId = staffId ?: this.staffId
        val capturedStaffName = staffName ?: this.staffName
        val session = when (val caja = cajaDelCobro?.takeIf { it.isNotBlank() }) {
            null -> sesionAbiertaDelAparato(capturedVenueId)
            CAJA_NINGUNA -> null
            CAJA_PRINCIPAL -> cajaAbierta(capturedVenueId, null)
            else -> cajaAbierta(capturedVenueId, caja)
        } ?: return null
        val id = llaveDelCobro?.takeIf { it.isNotBlank() }?.let { idDeLaVentaEnEfectivo(it) } ?: UUID.randomUUID().toString()
        val event = CashDrawerEventEntity(
            id = id,
            sessionId = session.id,
            venueId = capturedVenueId,
            type = CashDrawerEventType.CASH_SALE.name,
            amountCents = amountCents,
            note = null,
            staffId = capturedStaffId,
            staffName = capturedStaffName,
            orderId = orderId,
            createdAt = System.currentTimeMillis(),
            // hz:ddb06eb6:D2: la hora que viaja con este cobro, para que no cambie al subir. Es un adorno: si no se puede leer, la venta entra igual.
            horaDelCobro = llaveDelCobro?.takeIf { it.isNotBlank() }?.let { llave ->
                try {
                    pendingCashSales.horaDeLaCola(capturedVenueId, llave)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "No se pudo leer la hora del cobro $llave: ${e.message}")
                    null
                }
            },
            roundingCents = roundingCents,
            // Codex POS r3 #2: la venta de un cobro lleva su llave en la fila (sin llave, como antes: no se sabe).
            paymentIdempotencyKey = llaveDelCobro?.takeIf { it.isNotBlank() },
            paymentKeyKnown = llaveDelCobro?.isNotBlank() == true,
        )
        if (dao.insertarEventoSiNoExiste(event) == -1L) {
            Log.d(TAG, "💵 La venta del cobro $llaveDelCobro ya estaba en el cajón: no se anota dos veces")
            return dao.getEvent(id)
        }
        Log.d(TAG, "✅ Cash sale recorded: $amountCents, order: $orderId")

        // Compatibility push: the server deliberately drops client CASH_SALE because the
        // authoritative payment path already creates it. The batch shape still mirrors the
        // exact local drawer id so this producer can never erase identity from the contract.
        try {
            val body = cashDrawerSyncEventJson(event)
                .toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/venues/${event.venueId}/cash-drawer/sync")
                .post(body)
                .build()
            val code = withContext(Dispatchers.IO) { client.newCall(request).execute().use { it.code } }
            if (code !in 200..299) Log.e(TAG, "❌ API cash-sale sync failed: $code")
        } catch (e: Exception) {
            Log.e(TAG, "❌ API cash-sale sync error: ${e.message}")
        }
        return event
    }

    // MARK: - Close Session

    /**
     * Cierra la caja [sessionId], la que se CONTÓ (la hoja de cierre fija su id al abrirse), nunca «la abierta de la sucursal»:
     * con varias cajas abiertas, o si el sondeo trajo otra a media hoja, se cerraba la equivocada (hz:de3ca3e4:D1).
     *
     * Si la caja contada nació sin red y a media hoja el servidor confirmó ESA apertura, su fila local ya se mudó al id del
     * servidor: se encuentra por el alias ([AliasDeCaja]).
     *
     * El desenlace sale de aquí mismo ([CierreDeLaCaja.laCerroOtroAparato]), no de releer Room después: el historial puede
     * reescribir la fila en medio. `null` = esa caja ya no está abierta aquí y no fue otro aparato (se fundió con la de otro
     * aparato): no se cierra nada.
     */
    /**
     * El cierre no quedó guardado en la cola: no se cerró nada (Codex llave r4 #4). También (hz:211a4ce9:D3) si el servidor ya
     * contestó, pero la marca de su respuesta («la cerró otro aparato» o el corte «por confirmar») no se guardó en el disco: el
     * cierre sigue en la cola y se reintenta solo, y la cajera ve «No se pudo guardar el cierre» en vez de un cierre bueno.
     */
    class CierreNoGuardado : Exception("No se pudo guardar el cierre en la cola")

    /**
     * hz:211a4ce9:D3: la marca de la respuesta del cierre de una caja. [SIN_GUARDAR]: el servidor ya contestó, pero la marca no quedó
     * en el disco (el cierre sigue en la cola). [GUARDADA_DESPUES]: un reintento ya la guardó y sacó el cierre de la cola; si la hoja
     * sigue abierta con «Intenta de nuevo», ese toque no manda otro cierre con otra llave (Codex r1 #3). Vive en memoria: tras
     * reiniciar, la hoja ya no está y el cierre sigue en la cola.
     */
    private enum class MarcaDelCierre { SIN_GUARDAR, GUARDADA_DESPUES }

    private val marcasDeCierres = java.util.concurrent.ConcurrentHashMap<String, MarcaDelCierre>()

    private fun marcaDelCierre(sessionId: String): MarcaDelCierre? = idsRelacionados(sessionId).firstNotNullOfOrNull { marcasDeCierres[it] }

    private fun marcaDelCierreSinGuardar(sessionId: String): Boolean = marcaDelCierre(sessionId) == MarcaDelCierre.SIN_GUARDAR

    /** hz:ae1ef5f1:D3: espera al SERVIDOR [topeDelCierreMs] en total. Al vencer sale lo mismo que sin red: el corte queda «por confirmar». */
    suspend fun closeSession(sessionId: String, actualAmountCents: Int, note: String?): CierreDeLaCaja? {
        val vence = relojMonotonico() + topeDelCierreMs
        // La diferencia del corte suma las filas: si falta una que no se pudo reponer, no se cierra con un sobrante falso (Codex r5 #2 y r6 #2).
        if (!reponerEntradasEncoladas()) throw CierreNoGuardado()
        // Codex t14 r2 #3: la caja pudo recibir su id del servidor (y perder su fila provisional) entre leer el alias y leer la fila:
        // si no aparece, se relee el alias una vez.
        val session = cajaContadaAbierta(sessionId) ?: cajaContadaAbierta(sessionId)
        if (session == null) {
            // La caja contada ya está CERRADA aquí. Quién la cerró lo dice el SERVIDOR, no la fila (Codex t14 r2 #6).
            val cerrada = idsDeLaCaja(sessionId).firstNotNullOfOrNull { id ->
                dao.getSession(id)?.takeIf { it.status == CashDrawerStatus.CLOSED.name && it.venueId == venueId }
            } ?: return null
            // Un cierre NUESTRO de esa caja sigue en la cola (un segundo «Confirmar»): no se manda otro.
            if (tieneCierrePendiente(cerrada.id)) {
                // hz:211a4ce9:D3: si su marca no se pudo guardar, «Intenta de nuevo» reproduce la cola (el mismo cierre, misma llave).
                // Codex r2 #3: el desenlace sale de la marca en disco (la sincronización pudo guardarla entre las dos lecturas).
                if (!marcaDelCierreSinGuardar(cerrada.id)) return CierreDeLaCaja(filaDeLaCaja(cerrada.id) ?: cerrada, laCerroOtroAparato = laCerroOtroAparato(cerrada.id))
                reproducirHasta(vence)
                if (marcaDelCierreSinGuardar(cerrada.id)) throw CierreNoGuardado()
                return CierreDeLaCaja(filaDeLaCaja(cerrada.id) ?: cerrada, laCerroOtroAparato = laCerroOtroAparato(cerrada.id))
            }
            // Codex r1 #3: la sincronización ya terminó el cierre cuya marca no se había guardado (la hoja seguía en «Intenta de nuevo»):
            // se da su desenlace, sin mandar otro cierre con otra llave (el servidor diría 409 de un conteo que SÍ quedó).
            if (marcaDelCierre(cerrada.id) == MarcaDelCierre.GUARDADA_DESPUES) {
                return CierreDeLaCaja(filaDeLaCaja(cerrada.id) ?: cerrada, laCerroOtroAparato = laCerroOtroAparato(cerrada.id))
            }
            // Una provisional que el servidor nunca conoció (se archivó al fundirse con la caja de otro aparato): no hay a quién
            // preguntarle ni nada que cerrar. La pantalla pide revisar y volver a contar.
            if (!laConoceElServidor(cerrada.id)) return null
            // Este aparato la ve cerrada (el sondeo o el historial): se manda el cierre igual y el SERVIDOR decide. 409 ⇒ la marca;
            // 200 ⇒ seguía abierta y se cerró con este conteo. La fila no se toca: ya trae lo que el servidor sabe.
            if (!encolar(PendingDrawerOp("CLOSE", cerrada.id, actualAmountCents, note, UUID.randomUUID().toString(), System.currentTimeMillis(), autor = staffId, firma = firmaDe(staffId)))) {
                throw CierreNoGuardado()
            }
            reproducirHasta(vence)
            if (marcaDelCierreSinGuardar(cerrada.id)) throw CierreNoGuardado()
            return CierreDeLaCaja(filaDeLaCaja(cerrada.id) ?: cerrada, laCerroOtroAparato = laCerroOtroAparato(cerrada.id))
        }
        // 🔴 P1 (Codex + full-testing 27-ago): el cierre NO se pierde si no hay red. Si el POST
        // falla, queda encolado y se reproduce en cada sync y antes de abrir otra caja. El server
        // conserva la caja OPEN mientras tanto — y por eso el sync NO la vuelve a adoptar (ver
        // adoptServerSession): el conteo del cajero manda hasta que el server lo acepte.
        // 🔴 Codex llave r3 #4: se encola ANTES de cerrar en Room (y de tocar la red). Si el proceso muere entre las dos escrituras,
        // la corrida siguiente cierra aquí la caja con lo encolado ([cerrarEnLocalLoEncolado]) y lo manda con la misma llave.
        // La llave del cierre es el id de su evento CLOSE: el reintento de este mismo cierre recibe 200 (hz:de3ca3e4:D1).
        // Si la caja ya tiene un cierre encolado (murió entre las dos escrituras y la cajera volvió a contar), se termina ESE: un
        // segundo cierre con otra llave recibiría 409 y diría «la cerró otro aparato».
        val op = pendientes().firstOrNull { it.kind == "CLOSE" && it.rechazadaEn == null && it.sessionId in idsRelacionados(session.id) }
            ?: PendingDrawerOp("CLOSE", session.id, actualAmountCents, note, UUID.randomUUID().toString(), System.currentTimeMillis(), autor = staffId, firma = firmaDe(staffId))
                // Codex llave r4 #4: si la cola no lo guardó (en WINDOWS el archivo puede negarse), no se cierra aquí: un cierre que
                // nunca se mandará no puede verse como hecho. La caja sigue abierta y la cajera lo intenta otra vez.
                .also { if (!encolar(it)) throw CierreNoGuardado() }
        val updated = cerrarEnLocalSegun(op) ?: filaDeLaCaja(session.id) ?: session
        Log.d(TAG, "✅ Session closed locally: ${session.id}, actual: ${op.amountCents}")
        // Pasa por la cola: primero los ingresos/retiros pendientes de esta caja, y sólo entonces el cierre.
        reproducirHasta(vence)

        // La corrida que reprodujo ESTE cierre (la nuestra, o la de un sync que iba delante: van por el mismo candado) ya dejó la
        // marca si el servidor dijo 409 o 404. El corte sale de la fila resuelta por alias (Codex t14 r2 #4): si la caja recibió su
        // id del servidor a media corrida, la provisional ya no tiene sus movimientos.
        // hz:211a4ce9:D3: si esa marca no quedó en el disco, no es un cierre bueno: la cajera lo sabe y el cierre sigue en la cola.
        if (marcaDelCierreSinGuardar(session.id)) throw CierreNoGuardado()
        return CierreDeLaCaja(filaDeLaCaja(session.id) ?: updated, laCerroOtroAparato = laCerroOtroAparato(session.id))
    }

    /**
     * Cierra en Room la caja del cierre encolado [op], si sigue ABIERTA aquí (Codex llave r3 #4), con su conteo, su nota y su
     * evento CLOSE (id = la llave). Una caja ya cerrada (por este aparato o adoptada del servidor) no se toca. En una transacción
     * para no pisar una adopción del servidor que corra a la vez.
     */
    private suspend fun cerrarEnLocalSegun(op: PendingDrawerOp): CashDrawerSessionEntity? = enTransaccion {
        val fila = idsRelacionados(op.sessionId).firstNotNullOfOrNull { id ->
            dao.getSession(id)?.takeIf { it.status == CashDrawerStatus.OPEN.name }
        } ?: return@enTransaccion null
        val esperado = computeExpectedAmount(fila.id, fila.startingAmountCents)
        val cerrada = fila.copy(
            // hz:45c542ef:D4: el cierre pudo quedarse a medias y terminarlo la corrida de otra persona: es de quien contó.
            closedByStaffId = op.autor ?: staffId,
            closedByName = if (op.autor == null || op.autor == staffId) staffName else "",
            closedAt = op.at,
            actualAmountCents = op.amountCents,
            overShortCents = op.amountCents - esperado,
            closingNote = op.note,
            status = CashDrawerStatus.CLOSED.name,
        )
        dao.updateSession(cerrada)
        val llave = op.localId
        if (llave != null && dao.getEvent(llave) == null) {
            dao.insertEvent(
                CashDrawerEventEntity(
                    id = llave,
                    sessionId = fila.id,
                    venueId = fila.venueId,
                    type = CashDrawerEventType.CLOSE.name,
                    amountCents = op.amountCents,
                    note = op.note,
                    staffId = staffId,
                    staffName = staffName,
                    createdAt = op.at,
                ),
            )
        }
        cerrada
    }

    /** Los cierres encolados cuya caja sigue abierta aquí (el proceso murió entre encolar y cerrar en Room): se cierran ya. */
    private suspend fun cerrarEnLocalLoEncolado() {
        pendientes().filter { it.kind == "CLOSE" && it.rechazadaEn == null }.forEach { cerrarEnLocalSegun(it) }
    }

    private suspend fun cajaContadaAbierta(sessionId: String): CashDrawerSessionEntity? =
        idsDeLaCaja(sessionId).firstNotNullOfOrNull { id -> dao.getSession(id)?.takeIf { it.status == CashDrawerStatus.OPEN.name && it.venueId == venueId } }

    /** La fila de [sessionId] resuelta por alias: la del servidor si ya existe, si no la provisional. */
    private suspend fun filaDeLaCaja(sessionId: String): CashDrawerSessionEntity? =
        idsDeLaCaja(sessionId).asReversed().firstNotNullOfOrNull { dao.getSession(it) }

    /** ¿El servidor conoce esta caja? Un id del servidor no es UUID; una provisional (UUID) sólo si ya tiene alias. */
    private fun laConoceElServidor(sessionId: String): Boolean =
        runCatching { UUID.fromString(sessionId) }.isFailure || idsDeLaCaja(sessionId).size > 1

    // MARK: - Cola durable del cajón (cierres, ingresos y retiros sin confirmar)

    /**
     * 🔴 La cola se lee entera, se modifica y se reescribe entera. Sin exclusión mutua, dos de
     * esas secuencias entrelazadas se pisan: el replay confirma A y guarda `[]` con la foto vieja,
     * justo después de que el cajero encoló un retiro B — y B desaparece de la cola aunque siga
     * en Room, así que NUNCA llega al servidor (Codex, 4ª auditoría). Es dinero que se evapora
     * entre dos escrituras.
     *
     * `synchronized` y no un `Mutex` de corrutinas porque `encolar`/`quitar` se llaman también
     * desde código NO suspendido (la venta en efectivo, el egreso), y un candado que sólo cubre
     * la mitad de los escritores no es un candado.
     */
    private val candadoDeLaCola = Any()

    private fun pendientes(): MutableList<PendingDrawerOp> = pendientesDe(venueId)

    /**
     * Codex r1 #1 (hz:211a4ce9:D3): se lee bajo el candado de los escritores. En ANDROID, `commit()` pone el valor en la memoria ANTES
     * de escribirlo; si el disco falla, [SecureStorage] lo regresa. Sin el candado, quien leyera en medio (la sincronización que cierra
     * en Room lo encolado) vería un cierre que nunca quedó guardado.
     */
    private fun pendientesDe(sucursal: String): MutableList<PendingDrawerOp> = synchronized(candadoDeLaCola) {
        try {
            secureStorage.pendingDrawerOpsJson(sucursal)
                ?.let { json.decodeFromString(ListSerializer(PendingDrawerOp.serializer()), it) }
                ?.toMutableList() ?: mutableListOf()
        } catch (e: Exception) {
            Log.e(TAG, "❌ Cola del cajón ilegible: ${e.message}")
            mutableListOf()
        }
    }

    /** `false` = el disco no guardó la cola (hz:211a4ce9:D3): sigue la que había, en memoria y en disco. */
    private fun guardarPendientes(lista: List<PendingDrawerOp>, sucursal: String = venueId): Boolean {
        val guardada = runCatching {
            secureStorage.setPendingDrawerOpsJson(sucursal, if (lista.isEmpty()) null else json.encodeToString(ListSerializer(PendingDrawerOp.serializer()), lista))
        }.onFailure { Log.e(TAG, "❌ La cola del cajón no se guardó en el disco: ${it.message}") }.isSuccess
        // D40: la banda «N por sincronizar» sigue a la cola (es el único escritor de la cola).
        recontarMovimientosPorSubir()
        avisarCambio()
        return guardada
    }

    /**
     * Guarda la operación y contesta si de verdad QUEDÓ guardada.
     *
     * 🔴 El booleano existe para el hallazgo P3-4: `openSession` pasaba su apertura como `ademas`
     * SIEMPRE, y `reproducirPendientesYaConElCandado` la re-añade cuando ya no está en la cola
     * guardada — que es exactamente lo que pasa si el replay del sincronizador ganó el candado y
     * acaba de confirmarla. Resultado: un SEGUNDO `POST /open`, que es el defecto F2 otra vez, por
     * la puerta de al lado. Ahora el respaldo `ademas` se usa SÓLO cuando el disco falló de
     * verdad, que es el único caso para el que se escribió.
     */
    private fun encolar(op: PendingDrawerOp, sucursal: String = venueId): Boolean = synchronized(candadoDeLaCola) {
        // Codex t14 r2 #3 y #5: la caja pudo recibir su id del servidor (y la cola mudarse) entre leer la fila y encolar. Lo que no
        // es una apertura se encola ya con el id del servidor, o viajaría con uno que el servidor no conoce.
        val op = if (op.kind == "OPEN") op else op.copy(sessionId = idDelServidor(op.sessionId, sucursal))
        val lista = pendientesDe(sucursal).filter { !mismaOperacion(it, op) } + op
        // hz:211a4ce9:D3: el resultado del disco Y la relectura. En ANDROID la memoria ya traía la operación aunque el disco fallara:
        // la relectura sola decía «guardada» y el cierre se perdía si el proceso moría antes de mandarlo.
        guardarPendientes(lista, sucursal) && pendientesDe(sucursal).any { mismaOperacion(it, op) }
    }

    private fun quitar(op: PendingDrawerOp, sucursal: String = venueId) = synchronized(candadoDeLaCola) {
        guardarPendientes(pendientesDe(sucursal).filter { !mismaOperacion(it, op) }, sucursal)
    }



    /**
     * 🔴 LA COLA TAMBIÉN SE MUDA CUANDO LA CAJA ADOPTA EL ID DEL SERVIDOR.
     *
     * `adoptServerSession` ya mudaba los eventos de Room, pero la cola durable seguía nombrando a
     * la caja provisional. Un retiro encolado contra ese id viajaba con `sessionId=<uuid local>`,
     * el servidor contestaba 404 «esa caja no existe en este negocio» — que es REINTENTAR, no un
     * descarte — y el movimiento se quedaba dando vueltas para siempre, bloqueando además el
     * cierre. La cola tiene que hablar de la MISMA caja que Room.
     *
     * 🔴 Y por eso [ventana] existe: cuando la caja adoptada es de OTRO APARATO, mudar la cola
     * entera le mandaba MI retiro con SU `sessionId` y le fabricaba un faltante del tamaño exacto
     * del retiro. Qué viaja, qué se queda y qué se MARCA para que el cajero lo vea lo decide
     * [colaTrasAdoptarLaCaja], que es pura. `null` = múdalo todo — el caso de siempre, cuando la
     * caja adoptada es la mía.
     */
    private suspend fun reapuntarPendientes(
        deSesion: String,
        aSesion: String,
        ventana: Long? = null,
        /** `true` = [aSesion] es la MISMA apertura que [deSesion] (eco de su llave): su cierre viaja aunque el alias no se haya leído. */
        mismaApertura: Boolean = false,
    ) {
        // hz:fa9f0001:D1: con ventana, la cola sigue a la hora de su fila (ver [colaTrasAdoptarLaCaja]). Se lee antes del candado de la cola.
        val horaDeLaFila = if (ventana == null || deSesion == aSesion) emptyMap() else dao.getSessionEvents(deSesion).associate { it.id to it.createdAt }
        reapuntarLaCola(deSesion, aSesion, ventana, mismaApertura, horaDeLaFila)
    }

    private fun reapuntarLaCola(
        deSesion: String,
        aSesion: String,
        ventana: Long?,
        mismaApertura: Boolean,
        horaDeLaFila: Map<String, Long>,
    ) = synchronized(candadoDeLaCola) {
        if (deSesion == aSesion) return@synchronized
        val lista = pendientes()
        if (lista.none { it.sessionId == deSesion }) return@synchronized
        val nueva = colaTrasAdoptarLaCaja(
            lista, deSesion, aSesion, ventana, System.currentTimeMillis(),
            cierreViaja = mismaApertura || idDelServidor(deSesion) == aSesion,
            horaDeLaFila = horaDeLaFila,
        )
        if (nueva == lista) return@synchronized
        guardarPendientes(nueva)
        Log.d(TAG, "🔀 Cola del cajón reapuntada: $deSesion → $aSesion (ventana=$ventana)")
    }

    /**
     * 🔴 La identidad de una operación es su `localId`, NO su caja (hallazgo M1).
     *
     * Dos retiros de $50 de la misma caja son operaciones distintas: sin el localId, quitar uno
     * quitaba los dos (Codex, 4ª auditoría). Y adoptar la caja del servidor le CAMBIA el
     * `sessionId` a la fila guardada, así que comparar por `(kind, sessionId)` dejaba de casar en
     * cuanto el renombre no se aplicaba a las dos copias: entradas ya confirmadas que se quedaban
     * en la cola y rechazos que nunca se registraban.
     *
     * Un CLOSE no lleva localId, y ahí la caja basta — sólo puede haber un cierre por caja.
     */
    private fun mismaOperacion(a: PendingDrawerOp, b: PendingDrawerOp) = when {
        a.kind != b.kind -> false
        a.localId != null || b.localId != null -> a.localId == b.localId
        else -> a.sessionId == b.sessionId
    }

    /**
     * 🔴 Lo que el cajero TIENE que ver antes de cerrar: movimientos que el servidor rechazó
     * de plano. Existe dinero en el cajón físico que el servidor nunca va a conocer, y sin
     * este aviso el arqueo saldría con un faltante que nadie sabe explicar.
     */
    data class OperacionRechazada(
        val kind: String,
        val sessionId: String,
        val amountCents: Int,
        val motivo: String,
        /** Identidad ÚNICA de la fila. Dos retiros de $50 de la misma caja no son el mismo aviso. */
        val localKey: String,
    )

    fun operacionesRechazadas(sessionId: String? = null): List<OperacionRechazada> =
        pendientes().filter { it.rechazadaEn != null && (sessionId == null || it.sessionId == sessionId) }
            .map { OperacionRechazada(it.kind, it.sessionId, it.amountCents, it.motivoDelRechazo ?: "El servidor no la aceptó.", llaveDe(it)) }

    private fun llaveDe(op: PendingDrawerOp) = "${op.kind}|${op.sessionId}|${op.localId ?: ""}"

    /**
     * El cajero ya lo vio y decidió qué hacer con ese dinero: se saca de la cola.
     *
     * 🔴 NUNCA borra una APERTURA (hallazgo I4). Sobre un movimiento, «Ya lo vi» cierra el asunto:
     * el dinero se movió en el cajón y alguien lo anotará. Sobre una apertura no cierra nada — deja
     * la caja en un limbo del que no hay salida: sus movimientos darían 404 para siempre, su cierre
     * queda bloqueado, y al desaparecer la fila desaparece también la barrera de entrada. Para una
     * apertura el único camino es [reintentarApertura].
     */
    suspend fun descartarRechazada(localKey: String) {
        // 🔴 Un retiro rechazado se lleva su papel PRIMERO: mientras exista la marca, la recuperación de Caja no lo imprime; sin la
        // marca, ya nada lo protegería. Si no se puede quitar, el aviso se queda (se vuelve a tocar «Ya lo vi»).
        val retiro = pendientes().firstOrNull { it.kind == "PAY_OUT" && it.rechazadaEn != null && llaveDe(it) == localKey }
        retiro?.localId?.let { id ->
            runCatching { comprobantes?.quitar(venueId, id) }
                .onFailure { Log.e(TAG, "❌ No se pudo quitar el papel del retiro rechazado: ${it.message}"); return }
        }
        // hz:da5edf63:D1: y su renglón deja de contar ANTES de soltar la marca: sin ella nadie sabría que no se registró.
        val rechazada = pendientes().firstOrNull { it.rechazadaEn != null && llaveDe(it) == localKey }
        if (rechazada != null && !apartarNoRegistrado(rechazada)) return
        synchronized(candadoDeLaCola) {
            guardarPendientes(pendientes().filter { it.kind == "OPEN" || it.rechazadaEn == null || llaveDe(it) != localKey })
        }
    }

    /**
     * Vuelve a poner en juego una APERTURA rechazada: se le quita la marca y el siguiente replay la
     * intenta otra vez. Es lo único que el cajero puede hacer con ella, y por eso el aviso de una
     * apertura dice «Reintentar» y no «Ya lo vi» (hallazgo I4).
     *
     * 🔴 Espera su turno con el candado del REPLAY (Codex apps r12): si reviviera a media corrida, la corrida seguiría con su foto de la
     * cola y mandaría lo de detrás (el cierre de otra caja, con su último pase) antes que esta apertura, rompiendo el FIFO. Sólo cambia
     * la cola bajo el candado; el replay que sigue lo dispara quien llama (no se anidan).
     */
    suspend fun reintentarApertura(localKey: String) {
        reintentando += localKey
        try {
            candadoDelReplay.withLock {
                synchronized(candadoDeLaCola) {
                    guardarPendientes(
                        pendientes().map {
                            if (it.kind == "OPEN" && llaveDe(it) == localKey) it.copy(rechazadaEn = null, motivoDelRechazo = null) else it
                        },
                    )
                }
            }
        } finally {
            reintentando -= localKey
        }
    }

    /** Aperturas cuyo «Reintentar» espera su turno: el disco todavía las dice rechazadas, pero ya van a subir ([efectivoAntesDeAbrir]). */
    private val reintentando = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    // MARK: - Avisos de adopción (hallazgo I1)

    /** Una caja que se adoptó del servidor en vez de crear la del cajero. Ver [textoDeAdopcion]. */
    data class CajaAdoptada(
        val sessionId: String,
        val openedByName: String,
        val openedAtMillis: Long,
        val fondoServidorCents: Int,
        val fondoLocalCents: Int,
    )

    private fun avisosDeAdopcion(): List<AvisoDeAdopcion> = try {
        secureStorage.drawerAdoptionNoticesJson(venueId)
            ?.let { json.decodeFromString(ListSerializer(AvisoDeAdopcion.serializer()), it) } ?: emptyList()
    } catch (e: Exception) {
        Log.e(TAG, "❌ Avisos de adopción ilegibles: ${e.message}")
        emptyList()
    }

    private fun guardarAvisos(lista: List<AvisoDeAdopcion>) = secureStorage.setDrawerAdoptionNoticesJson(
        venueId,
        if (lista.isEmpty()) null else json.encodeToString(ListSerializer(AvisoDeAdopcion.serializer()), lista),
    )

    /**
     * 🔴 Deja constancia de que ESTA apertura no creó una caja: adoptó la que ya estaba. El fondo
     * que el cajero contó NO quedó registrado en ninguna parte del servidor, y él es el único que
     * puede resolverlo (con un ingreso, o avisándole al dueño). Ver [textoDeAdopcion].
     *
     * 🔴 **No se crea ningún movimiento de dinero automáticamente**: meter el fondo local como un
     * PAY_IN sería inventar un ingreso que nadie autorizó.
     */
    private fun anotarAdopcion(op: PendingDrawerOp, server: CashDrawerSessionEntity, llaveDelServidor: String? = null) = synchronized(candadoDeLaCola) {
        // 🔴 LA CAJA PROPIA NO SE «ADOPTA» (F2). Si el servidor devuelve MI caja —mismo aparato,
        // misma persona y mismo fondo— es que mi apertura sí aterrizó y sólo se perdió su respuesta.
        // Decirle al cajero «se adoptó la caja abierta por …» sobre su propia caja es una mentira
        // que además ENTRENA a ignorar el aviso, y el día que adopte la caja de otro de verdad no
        // lo va a leer.
        //
        // Con el echo de la llave (N1) la decisión es exacta; sin él (servidor viejo) queda la regla
        // heurística y su residuo, declarado en [esMiPropiaCaja].
        if (esMiPropiaCaja(server, op, deviceName, staffId, llaveDelServidor)) {
            Log.d(TAG, "🔁 El servidor devolvió MI propia caja (${server.id}): no es una adopción, no se avisa")
            return@synchronized
        }
        val aviso = AvisoDeAdopcion(
            sessionId = server.id,
            openedByName = server.openedByName,
            openedAtMillis = server.openedAt,
            fondoServidorCents = server.startingAmountCents,
            fondoLocalCents = op.amountCents,
        )
        guardarAvisos(avisosDeAdopcion().filter { it.sessionId != aviso.sessionId } + aviso)
        Log.w(TAG, "🔗 Caja adoptada: ${server.id} (fondo del server ${server.startingAmountCents}, local ${op.amountCents})")
    }

    fun cajasAdoptadas(): List<CajaAdoptada> = avisosDeAdopcion().map {
        CajaAdoptada(it.sessionId, it.openedByName, it.openedAtMillis, it.fondoServidorCents, it.fondoLocalCents)
    }

    /** El cajero cerró el aviso. Sólo desaparece cuando él lo cierra: nunca solo. */
    fun descartarAvisoDeAdopcion(sessionId: String) = synchronized(candadoDeLaCola) {
        guardarAvisos(avisosDeAdopcion().filter { it.sessionId != sessionId })
    }

    private fun marcarRechazada(op: PendingDrawerOp, motivo: String, sucursal: String = venueId) = synchronized(candadoDeLaCola) {
        val lista = pendientesDe(sucursal).map {
            if (mismaOperacion(it, op)) it.copy(rechazadaEn = System.currentTimeMillis(), motivoDelRechazo = motivo) else it
        }
        guardarPendientes(lista, sucursal)
    }

    /**
     * hz:fa9f0001:D2 (dirección A; Codex r3 #2): sólo el «no» de `checkPermission` por `payments:create` (el permiso de la ruta) borra la
     * entrada al momento. Un 400/409/422 o un JSON de un intermediario no se distinguen con certeza: se quedan en la cola, como antes, y
     * el replay los avisa con «Ya lo vi».
     */
    private fun esRechazoDeAvoqado(code: Int, cuerpo: String): Boolean =
        code == 403 && RespuestaProhibida.esFaltaDePermiso(cuerpo, "payments:create")

    /**
     * El mensaje del servidor si lo trae, en español (el «Permission … required» se traduce aquí, para el aviso al momento y
     * para la tarjeta «Un movimiento no se registró»; visto en la SAMSUNG, full-testing 15-dic); si no, uno que el cajero pueda leer.
     */
    private fun mensajeDeRechazo(code: Int, cuerpo: String): String = try {
        json.parseToJsonElement(cuerpo).jsonObject["message"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() && it != "null" }
            ?.let { com.avoqado.pos.core.data.network.ServerErrorText.humanize(it) } ?: "El servidor lo rechazó (error $code)."
    } catch (_: Exception) { "El servidor lo rechazó (error $code)." }

    /**
     * 🔴 «Esta caja todavía no llega al servidor» — lo que la pantalla necesita para DECIRLO.
     * Ver [estadoDeAperturaVisible].
     */
    fun estadoDeApertura(sessionId: String?): EstadoDeLaApertura {
        val estado = estadoDeAperturaVisible(pendientes(), sessionId)
        // hz:8095744c:D10: se perdió la respuesta, pero `/current` ya la devolvió con MI llave (sólo así nace un alias con [servidor]): el
        // SERVIDOR la tiene. Su `OPEN` sigue en la cola y los cobros esperan igual; esto sólo decide qué dice la pantalla.
        val yaLaTiene = estado == EstadoDeLaApertura.PENDIENTE && aliasDeCajas().any { it.servidor == sessionId }
        return if (yaLaTiene) EstadoDeLaApertura.CONFIRMADA else estado
    }

    /**
     * 🔴 Le pone llave determinista a los movimientos legados ANTES de reproducir (P2 #6).
     *
     * Se escribe en la cola, no sólo en la copia que va al cable: así la identidad de la entrada
     * (`mismaOperacion`, que compara por `localId`) deja de ser ambigua y confirmarla o marcarla
     * no puede llevarse por delante al retiro de al lado. Es idempotente: la llave se deriva de la
     * propia entrada, así que correrlo dos veces da lo mismo.
     */
    private fun completarLlavesLegadas() = synchronized(candadoDeLaCola) {
        val lista = pendientes()
        if (lista.none { necesitaLlaveLegada(it) }) return@synchronized
        guardarPendientes(conLlavesLegadas(lista))
        Log.w(TAG, "🔑 Movimiento(s) de una versión anterior sin llave: se les puso una determinista")
    }

    /** La caja ya se contó: su cierre sigue en la cola, o está cerrada aquí. Ver la guarda de [adoptServerSession]. */
    private fun tieneCierreAtado(caja: CashDrawerSessionEntity): Boolean =
        caja.status == CashDrawerStatus.CLOSED.name || tieneCierrePendiente(caja.id)

    /** Visible para test: ¿hay un cierre de ESTA caja esperando al server? */
    fun tieneCierrePendiente(sessionId: String): Boolean {
        val ids = idsRelacionados(sessionId)
        return pendientes().any { it.kind == "CLOSE" && it.sessionId in ids }
    }


    /** Lo que una corrida del replay adoptó, indexado por el id LOCAL con el que estaba encolada. */
    data class ResultadoDelReplay(val adoptadas: Map<String, CashDrawerSessionEntity> = emptyMap())

    /**
     * 🔴 SE REPRODUCE EN EL ORDEN EN QUE SE GUARDÓ, sin importar el tipo (hasta el 17-nov era «por `at`», la hora del aparato,
     * que alguien puede mover: hz:nube0000:na293737).
     *
     * Antes se ordenaba por TIPO y globalmente (`OPEN → PAY_* → CLOSE` sobre TODA la cola), y eso
     * era el hallazgo C1: con la caja A cerrada sin red y la caja B abierta después, el `OPEN(B)`
     * salía SIEMPRE antes que el `CLOSE(A)`. El servidor —que sólo admite un turno abierto por
     * negocio— ligaba B a la caja A que seguía abierta, el cliente lo leía como «mi apertura se
     * confirmó», borraba `OPEN(B)` de la cola y mandaba los movimientos de B contra A: el arqueo de
     * A quedaba firmado con dinero ajeno y la caja B no existía ni iba a existir. Dentro de UNA
     * caja el orden no cambia: su apertura se encola al crearla, así que ya es la primera de la lista.
     *
     * 🔴 Y LA BARRERA ES LA OTRA MITAD: la corrida se DETIENE en la primera entrada que quede en
     * REINTENTAR —sea apertura, movimiento o cierre—. Nada posterior en el tiempo se manda, así que
     * el `OPEN(B)` no puede adelantarse a un `CLOSE(A)` que no aterrizó. Ordenar sin detenerse
     * dejaría el mismo defecto para la segunda pasada.
     *
     * Corre al entrar a Caja, en cada sync, al cerrar y al abrir otra caja.
     */
    internal suspend fun reproducirPendientes(ademas: PendingDrawerOp? = null): ResultadoDelReplay =
        candadoDelReplay.withLock {
            // 🔴 D80: la corrida manda con UNA sesión: la de la pasada que la corre (`PaymentSyncService`, el outbox) o, si nadie la
            // trae, la que hay al empezar. Si a media corrida entra otra persona (el cierre automático no detiene nada), sus
            // peticiones no salen con la sesión ni a la sucursal de ella: `AuthInterceptor` las frena (`SesionCambiada`), la
            // operación se queda en la cola sin marcarse ni contar intentos y la sube la pasada de quien entró.
            val sello = selloDeLaPasadaEnCurso() ?: secureStorage.generacion
            withContext(PasadaConSello(sello)) {
                reproducirPendientesYaConElCandado(ademas).also {
                    pedirElHistorialSiQuedoPorConfirmar()
                    pedirLaFotoSiFalto()
                }
            }
        }

    /** Salida A: las cajas cuya apertura se confirmó en esta corrida sin foto ni número: se pide su `/current` al terminarla. */
    private val cajasQuePidenFoto = mutableSetOf<String>()

    private suspend fun pedirLaFotoSiFalto() {
        val cajas = cajasQuePidenFoto.toList()
        cajasQuePidenFoto.clear()
        for (caja in cajas) {
            try {
                pedirCajaAbiertaAlServidor(caja = caja)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "⚠️ /current tras una apertura sin foto: ${e.message}")
            }
        }
    }

    /** Un cierre de esta corrida recibió el 200 corto (sin su corte): se pide `/history` al terminarla (W1). */
    @Volatile private var historialTrasElCierre = false

    /** W1: trae el corte oficial ya. Si `/history` falla, el corte sigue «por confirmar» y lo trae la siguiente sincronización. */
    private suspend fun pedirElHistorialSiQuedoPorConfirmar() {
        if (!historialTrasElCierre) return
        historialTrasElCierre = false
        try {
            syncHistory()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "⚠️ Historial tras el 200 corto sin respuesta: ${e.message}")
        }
    }

    /**
     * hz:ae1ef5f1:D3: lo más que la cajera espera al SERVIDOR al cerrar su caja, desde que confirma, y lo pendiente de la anterior al abrir
     * otra. Cuenta todo: el turno del candado, lo que va delante en la cola, el cierre y su historial. 8 s, como [topeDelRetiroMs].
     */
    internal var topeDelCierreMs = 8_000L

    /** Aquí corre la cola que la pantalla dejó de esperar: sobrevive a la hoja y a su ViewModel. */
    private val alcanceDeLaCola = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * [reproducirPendientes], esperándola sólo hasta [vence] ([relojMonotonico]).
     *
     * 🔴 Vencer NO la corta, sólo deja de esperarla: puede estar escribiendo en Room lo que el SERVIDOR ya aceptó. Sigue con su candado y
     * su sello (D80), y lo que traiga (el corte oficial, «la cerró otro aparato», un rechazo) se ve igual que cuando vuelve la red.
     */
    private suspend fun reproducirHasta(vence: Long) {
        val corrida = alcanceDeLaCola.async { reproducirPendientes() }
        corrida.invokeOnCompletion { if (it != null) Log.e(TAG, "❌ El replay del cajón falló: ${it.message}") }
        withContext(Dispatchers.IO) { withTimeoutOrNull(vence - relojMonotonico()) { corrida.await() } }
    }

    /**
     * 🔴 UN SOLO VUELO — F2, medido el 5-sep-2026 en una Samsung SM-X133.
     *
     * Al entrar a Caja salieron DOS `POST /open` con 48 ms de diferencia (11:31:27.131 y .179),
     * los dos 201: el primero creó la caja y el segundo recibió `cajaCreada:false` sobre esa misma
     * caja recién creada. La pantalla lo leyó como adoptar la caja de OTRO y la hora saltó de la
     * real (10:22) a la del servidor (10:31). Con un aparato sólo se pierde el fondo de la vista;
     * con dos, un aviso falso TAPA una adopción de verdad.
     *
     * Causa: `syncAndLoad()` y `loadCurrentSession()` disparan el replay casi a la vez, y cada uno
     * leía la MISMA cola antes de que el otro quitara nada. El candado hace que la segunda llamada
     * espere y encuentre la cola ya vacía — que es exactamente lo que debe pasar.
     *
     * Es un `Mutex` de corrutinas (no `synchronized`) porque el cuerpo SUSPENDE en cada POST, y
     * bloquear un hilo mientras se espera la red sería peor que el defecto. No es reentrante y no
     * hace falta que lo sea: ningún camino de dentro (`enviarApertura`, `fireApiClose`,
     * `reproducirMovimiento`, `adoptServerSession`) vuelve a llamar aquí — verificado.
     *
     * [addPayOut] ya no lo toma (hz:ae1ef5f1:D1): el replay se detiene en el retiro que todavía se puede deshacer ([entradasEnVuelo]).
     * [guardarApertura] tampoco (hz:ae1ef5f1:D3): le basta [candadoDeLaEntrada].
     */
    private val candadoDelReplay = Mutex()

    /**
     * 🔴 EL CAJÓN PRIMERO, LOS COBROS DESPUÉS — el punto de entrada del sincronizador de pagos.
     *
     * Devuelve `true` si los cobros encolados pueden salir detrás. Ver [losCobrosPuedenSalir] para
     * el porqué (F1: un cobro que llega antes que su apertura nace huérfano para siempre).
     *
     * Nunca lanza: si el replay truena, se registra y se sigue. Y la barrera es **de datos, no de
     * errores** — si ni siquiera se pudo leer la cola, los cobros salen. Un fallo interno que se
     * repitiera congelaría la cola de cobros sin que nadie pudiera verlo; la barrera vale sólo
     * mientras haya una apertura viva esperando, que es lo que de verdad protege el dinero.
     */
    suspend fun sincronizarCajonPrimero(): Boolean {
        runCatching { reproducirPendientes() }
            .onFailure {
                Log.e(TAG, "❌ El replay del cajón falló: ${it.message}")
                // Se cayó a medias: no se sabe si retuvo el cierre, así que el sincronizador no le cuenta un intento.
                cierreRetenidoEnLaUltimaCorrida = null
            }
        val estado = runCatching { estadoDeLosCobros(pendientes(), reloj()) }
            .getOrDefault(EstadoDeLosCobros.LIBRES)
        publicarEstadoDeLosCobros(estado)
        if (estado == EstadoDeLosCobros.ENVIADOS_SIN_CAJA) {
            Log.w(TAG, "⏱️ La apertura lleva más de 30 min sin llegar: los cobros salen SIN caja (quedarán fuera de turno)")
        }
        // Un cobro SIN caja (versión anterior) espera a la apertura pendiente, también mientras un cierre espera a sus ventas
        // (Codex apps r1 #5, como iOS): el sincronizador lo salta sin detener a los cobros de una caja confirmada, así que no
        // cierra el ciclo «el cierre espera a sus cobros, que esperan detrás de éste». Los cobros CON caja los decide
        // [cajasQueEsperanSuApertura], fila por fila.
        return estado != EstadoDeLosCobros.ESPERANDO_LA_APERTURA
    }

    /**
     * 🔴 LA VOZ DE LA BARRERA (P2-4). Lo que la banda de arriba tiene que decir mientras los cobros
     * esperan a que la caja llegue al servidor — o mientras salen sin ella.
     *
     * Se publica desde [sincronizarCajonPrimero] y desde el replay, que son los dos momentos en que
     * el hecho puede cambiar. No hay temporizador propio: el sincronizador de cobros ya corre al
     * reconectar y cada 15 min, y la banda cambia EXACTAMENTE cuando cambia el comportamiento —
     * nunca antes, que sería mentir, ni mucho después.
     */
    private val _estadoDeLosCobros = MutableStateFlow(EstadoDeLosCobros.LIBRES)
    val estadoDeLosCobros: StateFlow<EstadoDeLosCobros> = _estadoDeLosCobros.asStateFlow()

    /**
     * Cuántas ventas espera el cierre de caja que la barrera 2 retiene ahora (0 = ninguno). Es la banda
     * [textoDelCierreQueEspera]; se publica al terminar cada corrida del replay.
     */
    private val _cierreEsperaVentas = MutableStateFlow(0)
    val cierreEsperaVentas: StateFlow<Int> = _cierreEsperaVentas.asStateFlow()

    /**
     * Las cajas cuya apertura todavía espera al servidor (barrera 1 por caja, [cajasEsperandoApertura]). Lo leen el
     * sincronizador de cobros y el outbox DESPUÉS de [sincronizarCajonPrimero], para evaluar la caja de CADA fila.
     */
    fun cajasQueEsperanSuApertura(): Set<String> =
        runCatching { cajasEsperandoApertura(pendientes(), reloj()) }.getOrDefault(emptySet())

    /** Cuántas operaciones vivas (sin rechazo) le quedan a la cola del cajón. Lo usan las vueltas de `syncNow`. */
    /**
     * hz:fa9f0001:D4 (dirección A): CUÁNDO vence (hora absoluta) la espera de la apertura que falló CON RED ([aperturaEnBackoff]); null =
     * ninguna espera. La usa el reloj propio de `PaymentSyncService`: una hora fija no se mueve con otros movimientos de la caja, y sólo
     * un fallo nuevo con red la vuelve a fechar. Una vencida hace mucho también cuenta: el reloj la intenta una vez por cada fecha.
     */
    fun vencimientoDeLaApertura(): Long? = runCatching {
        pendientes().asSequence()
            .filter { it.kind == "OPEN" && it.rechazadaEn == null }
            .mapNotNull { op -> op.ultimoReintentoEn?.let { it + backoffDeLaApertura(op) } }
            .minOrNull()
    }.getOrNull()

    fun operacionesVivasDelCajon(): Int = runCatching { pendientes().count { it.rechazadaEn == null } }.getOrDefault(0)

    /**
     * 🔴 EL ID DE LA CAJA DE UN COBRO, COMO LO CONOCE EL SERVIDOR (efectivo sin red en el turno correcto, 21-oct-2026).
     *
     * - el alias, si la caja era local y el servidor confirmó ESA MISMA apertura ([AliasDeCaja]);
     * - `null` si la caja sigue local sin alias (su apertura no ha llegado, la rechazaron, o se adoptó la caja de OTRO
     *   aparato): el cobro sube SIN el campo, como hoy — nunca con un id que el servidor no conoce;
     * - el mismo id si es una caja que el servidor ya conoce (abierta con red, o adoptada de otro aparato, Review Focus #5).
     */
    fun idDeCajaParaElServidor(id: String?, venue: String? = null): String? {
        val caja = id?.takeIf { it.isNotBlank() } ?: return null
        val sucursal = venue?.takeIf { it.isNotBlank() } ?: venueId
        aliasDeCajas(sucursal).firstOrNull { it.local == caja }?.let { return it.servidor }
        // Una caja abierta antes de esta versión no quedó anotada como local: mientras su apertura siga en la cola (o la
        // hayan rechazado) también es local sin alias.
        if (pendientesDe(sucursal).any { it.kind == "OPEN" && it.sessionId == caja }) return null
        return caja
    }

    /**
     * La sesión cuyo corte se pide, por su hora de apertura (el corte siempre pide desde `openedAt`). Si dos cajas abrieron en el
     * mismo milisegundo gana la del aparato. Si no se puede leer Room, el desglose sale sin `sesionId`, como antes.
     */
    private suspend fun sesionQueAbrioEn(openedAt: Long): String? = runCatching {
        val sucursal = venueId
        val candidatas = (dao.getOpenSessionsDeTodasLasCajas(sucursal) + dao.getClosedSessions(sucursal)).filter { it.openedAt == openedAt }
        (candidatas.firstOrNull { it.cajaId == cajaActual() } ?: candidatas.firstOrNull())?.id
    }.getOrNull()

    private fun aliasDeCajas(sucursal: String = venueId): List<AliasDeCaja> = leerAliasDeCajas(secureStorage, sucursal)

    /** Lo que nombra a una caja y todavía puede mandarse: no se le poda el alias ([aliasTrasPodar]). */
    private suspend fun cajasReferenciadas(): Set<String> =
        pendingCashSales.cajasReferenciadas(venueId) + pendientes().map { it.sessionId }

    /**
     * Los cobros de [caja] que suben solos, contando los guardados con el id LOCAL de esa caja (traducidos por el
     * alias). Un fallo al leer las colas no retiene el cierre: es la barrera de DATOS, no de errores (igual que
     * [sincronizarCajonPrimero]); el cierre sale como hoy y lo registra el log.
     */
    private suspend fun cobrosPorSubirDe(caja: String, cierre: PendingDrawerOp): Int = try {
        val alias = aliasDeCajas()
        pendingCashSales.cajasDeCobrosPorSubir(venueId).count { delCobro ->
            // r2 #2: también los de una apertura que el SERVIDOR ligó a ESTA gaveta (viajan con su llave y él los pone aquí).
            delCobro == caja || alias.firstOrNull { it.local == delCobro }?.let { it.servidor == caja || it.ligada == caja } == true
        } + cobrosSinCajaAntesDelCierre(caja, cierre, alias)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "❌ No se pudieron leer los cobros de la caja $caja; su cierre no se retiene: ${e.message}")
        0
    }

    /**
     * 🔴 vc-r3-final #2: los cobros SIN caja de ESA caja hechos antes del cierre (lo de antes de abrir) que siguen en la cola
     * ([PendingCashSales.cobrosSinCajaPorSubir]). vc-r4 #5: sin días de negocio ni zonas horarias (la del aparato puede no ser la de la
     * sucursal); el cobro y el cierre llevan el mismo reloj del aparato. Sin la sesión en el aparato no se sabe de qué caja es: 0, como
     * antes. Un fallo al leer tampoco retiene.
     */
    private suspend fun cobrosSinCajaAntesDelCierre(caja: String, cierre: PendingDrawerOp, alias: List<AliasDeCaja>): Int = try {
        // La caja puede llegar con el id del SERVIDOR (recién confirmada en esta corrida) y la fila seguir con el provisional.
        val sesion = dao.getSession(caja) ?: dao.getSession(cierre.sessionId)
            ?: alias.firstOrNull { it.servidor == caja }?.local?.let { dao.getSession(it) }
        if (sesion == null) 0 else pendingCashSales.cobrosSinCajaPorSubir(
            venueId,
            cajaDelCobro = sesion.cajaId?.takeIf { it.isNotBlank() } ?: CAJA_PRINCIPAL,
            hastaMillis = cierre.at,
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "❌ No se pudieron leer los cobros sin caja de $caja; su cierre no los espera: ${e.message}")
        0
    }

    /**
     * El cierre que la ÚLTIMA corrida TERMINADA del replay retuvo por sus cobros (barrera 2), o `null`. Lo escribe cada corrida al
     * TERMINAR (nunca al empezar: el replay va en fila con el de la pantalla de Caja, y una corrida que empieza justo después de la
     * del sincronizador borraba la marca antes de que éste la leyera —medido en la D3, 24-oct). Una corrida que se cae la limpia
     * ([sincronizarCajonPrimero]). Lo lee
     * [com.avoqado.pos.payment.data.PaymentSyncService] justo después de [sincronizarCajonPrimero] para saber a qué cierre
     * pedirle el pase ([solicitarPaseConServidor]): sólo a uno que de verdad se evaluó y se retuvo, nunca a uno que espera detrás de
     * otra operación (ése no ha empezado a esperar a sus ventas).
     */
    @Volatile private var cierreRetenidoEnLaUltimaCorrida: PendingDrawerOp? = null

    internal fun cierreQueEspera(): PendingDrawerOp? = cierreRetenidoEnLaUltimaCorrida

    /**
     * 🔴 PIDE UN PASE para estos cierres retenidos (lo llama SÓLO el sincronizador de cobros, al terminar una sincronización con esos
     * cierres retenidos por sus ventas, cuya subida de cobros corrió y cuya consulta de salud al servidor contestó): deja la evidencia,
     * con su hora en reloj MONOTÓNICO. No cuenta nada aquí: lo cuenta la SIGUIENTE corrida del replay que de verdad retenga ese cierre,
     * bajo su candado ([pasesTrasLaPeticion]); si esa corrida no llega a él (algo vivo delante, como una apertura que el cajero reintentó,
     * o ya salió), la petición se descarta (Codex apps r10–r11).
     */
    internal fun solicitarPaseConServidor(cierres: Collection<PendingDrawerOp>) {
        val ahora = relojMonotonico()
        cierres.filter { it.kind == "CLOSE" }.forEach { paseSolicitado[llaveDelCierre(it)] = ahora }
    }

    /** Las peticiones de pase pendientes, por cierre, con su hora monotónica. En memoria: tras un reinicio no hay ninguna. */
    private val paseSolicitado = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun llaveDelCierre(op: PendingDrawerOp) = op.localId ?: op.sessionId

    /**
     * Los pases de un cierre que ESTA corrida retiene, tras atender su petición pendiente: cuenta uno sólo si pasaron al menos
     * [ESPACIO_ENTRE_PASES_MS] de reloj monotónico desde el intento anterior de ese cierre en este proceso ([pasoDelCierre]); el
     * primero sólo arma. Lo cuenta en disco ([PendingDrawerOp.pasesConServidor]) y lo devuelve.
     */
    private fun pasesTrasLaPeticion(cierre: PendingDrawerOp): Int {
        val llave = llaveDelCierre(cierre)
        val cuando = paseSolicitado.remove(llave) ?: return cierre.pasesConServidor
        val paso = pasoDelCierre(intentoAnteriorDelCierre[llave], cuando)
        intentoAnteriorDelCierre[llave] = paso.intentoEn
        if (!paso.cuenta) return cierre.pasesConServidor
        val pases = cierre.pasesConServidor + 1
        synchronized(candadoDeLaCola) {
            val lista = pendientes()
            guardarPendientes(lista.map { if (it.kind == "CLOSE" && mismaOperacion(it, cierre)) it.copy(pasesConServidor = maxOf(it.pasesConServidor, pases)) else it })
        }
        Log.d(TAG, "🔁 Cierre retenido por sus ventas: un pase más con el servidor contestando ($pases/$PASES_DEL_CIERRE)")
        return pases
    }

    /**
     * El último intento contado (o el que armó la cuenta) de cada cierre retenido, en reloj monotónico y en MEMORIA: después de un
     * reinicio el primer intento vuelve a armar la cuenta (un reinicio retrasa el tope, nunca lo adelanta).
     */
    private val intentoAnteriorDelCierre = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * 🔴 SÓLO PARA PRUEBAS: el reloj del espacio entre pases. MONOTÓNICO (`System.nanoTime`, en milisegundos): cambiar la hora del
     * aparato no lo mueve y, en ANDROID, no avanza con el aparato dormido.
     */
    internal var relojMonotonico: () -> Long = { System.nanoTime() / 1_000_000 }

    /**
     * Guarda «[local] → [servidor]» (o, con [servidor] nulo, que [local] es una caja de este aparato que todavía no tiene
     * equivalencia) y poda ([aliasTrasPodar]). Un id local nunca cambia de caja del servidor: la primera confirmación manda.
     * [apertura] = la llave del `OPEN` de [local] (A2); se conserva al confirmar. `false` = el disco no lo guardó (`commit()`):
     * la adopción no sigue y se reintenta en la siguiente sincronización.
     */
    internal suspend fun guardarAliasDeCaja(local: String, servidor: String?, apertura: String? = null, ligada: String? = null): Boolean {
        if (local.isBlank() || local == servidor) return true
        // Se lee ANTES del candado (suspende). Si no se puede saber qué sigue en uso, no se poda nada: podar a ciegas podría tirar
        // el alias de una venta retenida y mandarla al turno equivocado.
        val referenciadas = try {
            cajasReferenciadas()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "❌ No se pudo saber qué cajas siguen en uso; no se poda ningún alias: ${e.message}")
            null
        }
        return try {
            synchronized(candadoDeLaCola) {
                val lista = aliasDeCajas()
                val previa = lista.firstOrNull { it.local == local }
                if (previa?.servidor != null) {
                    if (servidor != null && servidor != previa.servidor) {
                        Log.w(TAG, "⚠️ La caja $local ya era ${previa.servidor} en el servidor; no se vuelve $servidor")
                    }
                    return@synchronized
                }
                if (previa != null && servidor == null && (apertura == null || previa.apertura != null) && (ligada == null || previa.ligada != null)) {
                    return@synchronized
                }
                val nueva = lista.filter { it.local != local } +
                    AliasDeCaja(local, servidor, reloj(), apertura ?: previa?.apertura, ligada ?: previa?.ligada)
                // La recién escrita es la más reciente: entra sola entre los [TOPE_DE_ALIAS_SIN_USO] que se conservan.
                val podada = if (referenciadas == null) nueva else aliasTrasPodar(nueva, referenciadas)
                secureStorage.setDrawerSessionAliasesJson(venueId, json.encodeToString(ListSerializer(AliasDeCaja.serializer()), podada))
                avisarCambio()
                if (servidor != null) Log.d(TAG, "🔗 Alias de la caja: $local → $servidor")
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "❌ No se pudo guardar el alias de la caja $local: ${e.message}")
            false
        }
    }

    /**
     * Salida A: al confirmarse la apertura de [local], su alias conserva la llave [llave] de su `OPEN` (Codex a-código r1 #4) y, si el
     * SERVIDOR la ligó a la gaveta de otro aparato, esa gaveta en [ligada] (r2 #2), sin tocar su id del SERVIDOR.
     */
    private suspend fun anotarLaApertura(local: String, llave: String?, ligada: String?): Boolean {
        val previa = aliasDeCajas(venueId).firstOrNull { it.local == local }
        val faltaLlave = llave != null && previa?.apertura == null
        val faltaLigada = ligada != null && ligada != local && previa?.servidor == null && previa?.ligada == null
        if (!faltaLlave && !faltaLigada) return true
        return guardarAliasDeCaja(local, previa?.servidor, apertura = llave, ligada = ligada?.takeIf { faltaLigada })
    }

    /**
     * Salida A (A2): con qué id viaja la gaveta de un cobro. El del SERVIDOR si su apertura ya se confirmó (alias); si no, la llave
     * del `OPEN` de esa gaveta (el SERVIDOR la resuelve a su gaveta, también si la ligó a otra); `null` si la apertura fue
     * rechazada. Una gaveta que el servidor ya conoce viaja con su id. [idDeCajaParaElServidor] (la puerta del cobro) no cambia.
     */
    fun cajaDelCobroParaElServidor(id: String?, venue: String? = null): String? {
        val caja = id?.takeIf { it.isNotBlank() } ?: return null
        val sucursal = venue?.takeIf { it.isNotBlank() } ?: venueId
        val alias = aliasDeCajas(sucursal).firstOrNull { it.local == caja }
        alias?.servidor?.let { return it }
        val apertura = pendientesDe(sucursal).firstOrNull { it.kind == "OPEN" && it.sessionId == caja }
        if (apertura?.rechazadaEn != null) return null
        if (alias == null && apertura == null) return caja
        return alias?.apertura ?: apertura?.localId
    }

    private fun publicarEstadoDeLosCobros(nuevo: EstadoDeLosCobros) {
        _estadoDeLosCobros.value = nuevo
    }

    /**
     * 🔴 Marca un intento fallido de esta apertura hecho **CON RED** (P2-4, corregido en la ronda 2).
     *
     * Escribe dos cosas distintas con propósitos distintos:
     *  - `primerReintentoEn`, **sólo la primera vez**: es el arranque del tope. Si se reescribiera
     *    en cada intento, el tope nunca se cumpliría y los cobros esperarían para siempre — justo
     *    el defecto que el tope viene a cerrar.
     *  - `ultimoReintentoEn`, **siempre**: es el backoff, que por definición mira el último.
     *
     * 🔴 Y NO SE LLAMA SI EL INTENTO NO LLEGÓ AL SERVIDOR. Un fallo de red devuelve el mismo
     * `Reintentar` que un 5xx, así que antes abrir la caja con el WiFi apagado arrancaba el reloj
     * de la media hora en el acto (N-P2-1). Sin red el servidor ni se enteró: no hay espera que
     * reprochar ni POST del que hacer backoff. Quién lo decide: [intentoLlegoALaRed] sobre el
     * desenlace, con el pre-chequeo de [hayRedDelAparato] delante — nunca el monitor solo, que es
     * lo que dejaba el reloj muerto ante un 5xx (R2-P2-1).
     *
     * Se escribe en disco porque la espera tiene que sobrevivir a que la app se reinicie.
     */
    private fun marcarReintentoConRed(op: PendingDrawerOp, ahora: Long) = synchronized(candadoDeLaCola) {
        val lista = pendientes()
        if (lista.none { mismaOperacion(it, op) }) return@synchronized
        // 🔴 Se DICE en el log, y no es adorno: el arranque de este reloj es lo único que separa
        // «los cobros esperan media hora» de «los cobros esperan para siempre», y con la versión
        // anterior nunca ocurría ante un 5xx sin que nada lo delatara. Ahora se ve en logcat.
        val yaCorria = lista.firstOrNull { mismaOperacion(it, op) }?.primerReintentoEn != null
        if (yaCorria) {
            Log.d(TAG, "⏱️ Intento con red fallido: se refresca el backoff de la apertura de ${op.sessionId}")
        } else {
            Log.w(TAG, "⏱️ ARRANCA el reloj del tope de la barrera para ${op.sessionId}: el intento LLEGÓ al servidor y falló")
        }
        guardarPendientes(
            lista.map {
                if (mismaOperacion(it, op)) {
                    it.copy(primerReintentoEn = it.primerReintentoEn ?: ahora, ultimoReintentoEn = ahora)
                } else {
                    it
                }
            },
        )
    }

    /**
     * 🔴 ¿El APARATO tenía red ANTES de intentar? Pre-chequeo, nunca veredicto (R2-P2-1).
     *
     * Lee `isConnected` —el callback de `ConnectivityManager`— y NO `isFullyConnected`, que
     * incluye `isServerReachable`: esa segunda bandera la apaga el `ConnectivityInterceptor`
     * DURANTE el propio POST que estamos evaluando, así que consultarla después del intento era
     * preguntarle al testigo que el acusado acababa de sobornar. Quién decide si el intento contó
     * es [intentoLlegoALaRed], sobre el desenlace; esto sólo descarta el caso en que el aparato ni
     * siquiera tenía red al empezar.
     *
     * Se compone con AND, y por eso es seguro: para contar hacen falta las DOS cosas.
     */
    private fun hayRedDelAparato(): Boolean = conectividad.isConnected.value

    /** hz:45c542ef:D4: la firma de [staffId] si es quien está en la pantalla y todavía no tiene sesión. */
    private fun firmaDe(staffId: String?): String? = secureStorage.firmaSinSesion?.takeIf { staffId == secureStorage.userId }

    /** hz:45c542ef:D4: [envio] sale con la sesión de quien hizo [op], si la conserva en esta caja; si no, con la de la corrida, como siempre. */
    private suspend fun <T> conLaSesionDe(op: PendingDrawerOp, envio: suspend () -> T): T {
        val corrida = selloDeLaPasadaEnCurso() ?: secureStorage.generacion
        return withContext(PasadaConSello(secureStorage.selloDe(op.autor, corrida))) { envio() }
    }

    private suspend fun reproducirPendientesYaConElCandado(ademas: PendingDrawerOp?): ResultadoDelReplay {
        // 🔴 Las entradas legadas (sin `localId`) reciben su llave determinista ANTES de nada:
        // así se mandan como cualquier otro movimiento en vez de descartarse en silencio (P2 #6).
        completarLlavesLegadas()
        // Antes que los cierres: el corte local suma las filas.
        reponerEntradasEncoladas()
        // Codex llave r3 #4: un cierre encolado cuya caja sigue abierta aquí se cierra en Room antes de mandarlo.
        cerrarEnLocalLoEncolado()
        // 🔴 `ademas` es la operación que se ACABA de encolar. Se mezcla por si el almacén no la
        // devolvió (cola ilegible, disco lleno): la intención del cajero no puede depender de que
        // una lectura de disco funcione. Entra al final, así que sigue siendo la última y las
        // barreras la frenan igual — no es un atajo alrededor del orden, es un respaldo del disco.
        // Bajo [candadoDeLaEntrada]: una entrada que se está guardando todavía no tiene fila que confirmar (hz:b258abec:D3).
        // hz:fa9f0001:D2: y en el mismo candado, cuáles entradas y retiros tienen su primer envío en curso (el replay se detiene en ellos).
        val (guardadas, enVuelo) = candadoDeLaEntrada.withLock { pendientes() to entradasEnVuelo.toSet() }
        val todas = if (ademas != null && guardadas.none { mismaOperacion(it, ademas) }) guardadas + ademas else guardadas
        // Las ya rechazadas NO se reintentan: se quedan guardadas sólo para poder avisar.
        // 🔴 EN EL ORDEN EN QUE SE GUARDARON, nunca por `at` (hz:nube0000:na293737): `encolar` sólo agrega al final, así que la
        // lista ya es el orden de los hechos. `at` es la hora del aparato y alguien la mueve: con el reloj corregido a media cola,
        // el cierre (20:05) subía antes que el retiro guardado como 21:03 y el servidor firmaba un faltante falso.
        val lista = todas.filter { it.rechazadaEn == null }
        if (lista.isEmpty()) { cierreRetenidoEnLaUltimaCorrida = null; paseSolicitado.clear(); return ResultadoDelReplay() }
        var confirmados = 0
        // 🔴 Un movimiento RECHAZADO no detiene nada (30-dic, delegado por el founder: hz:29f1cd57:D2, `docs/decisiones-de-producto/precedentes.md`): el
        // «no» ya es la respuesta, su renglón dejó de contar y el aviso se queda hasta que lo cierren. Esperar a «Ya lo vi» no cambiaba el
        // corte y dejaba abierta la caja anterior: el turno siguiente se ligaba a ella. Lo que NO tiene respuesta sí detiene la corrida.
        // 🔴 UNA APERTURA SIN CONFIRMAR ES BARRERA DE ENTRADA: mientras el servidor no conozca la
        // caja, NADA de esa caja se manda — ni un retiro (contestaría 404 y volvería a la cola) ni
        // mucho menos el cierre, que firmaría el arqueo de una caja que allá no existe. Incluye las
        // rechazadas de corridas anteriores, por el mismo motivo de arriba.
        val aperturasSinConfirmar = todas.filter { it.kind == "OPEN" }.map { it.sessionId }.toMutableSet()
        // Adoptar la caja del servidor le cambia el id a lo que sigue en la cola, y esta lista se
        // tomó ANTES. El mapa traduce el resto de la corrida; la cola guardada ya la reapuntó
        // `adoptServerSession`.
        val renombres = mutableMapOf<String, String>()
        val adoptadas = mutableMapOf<String, CashDrawerSessionEntity>()
        // Cuántas ventas espera el cierre que esta corrida retuvo; 0 = evaluó uno y salió; nulo = no llegó a ninguno.
        var cierreRetenido: Int? = null
        var cierreQueEspera: PendingDrawerOp? = null
        for (original in lista) {
            // La caja pudo cambiar de id a media corrida (la apertura acaba de adoptar la del
            // servidor). La BARRERA se evalúa con el id ORIGINAL, que es como está la lista.
            val op = renombres[original.sessionId]?.let { original.copy(sessionId = it) } ?: original

            // hz:fa9f0001:D2: un solo envío por entrada. Su primer envío sigue en curso (quizá con el PIN del gerente esperando): la
            // corrida se detiene aquí, como en una barrera, y sigue cuando la entrada suelta su turno ([soltarLaEntrada]).
            // Codex r3 #3: se mira y se marca bajo el candado al llegar a ella (la lista de arriba puede ser vieja): si ya la soltó, sale.
            // Codex r4 #2: si ya terminó y el «no» la borró, la copia de arriba es vieja: no se manda.
            if (claveDeLaEntrada(venueId, original) in enVuelo) {
                val enVueloAun = candadoDeLaEntrada.withLock {
                    when {
                        claveDeLaEntrada(venueId, original) in entradasEnVuelo -> { colaDetenidaPorUnaEntrada = true; true }
                        // Codex r5 #1: también si quedó marcada como rechazada (su borrado de la cola pudo fallar).
                        pendientesDe(venueId).none { mismaOperacion(it, original) && it.rechazadaEn == null } -> null
                        else -> false
                    }
                }
                if (enVueloAun == true) {
                    Log.d(TAG, "⏸️ ${original.kind} ${original.localId} todavía espera su primer envío: la cola sigue cuando termine")
                    break
                }
                if (enVueloAun == null) continue
            }

            if (original.kind == "OPEN") {
                // 🔴 BACKOFF (N-P3-4): si esta apertura acaba de fallar CON RED, no se repite el
                // POST. Se DETIENE la corrida igual que un `Reintentar`, porque el hecho es el
                // mismo —la caja sigue sin existir en el servidor— y dejar pasar lo posterior
                // rompería la barrera de orden (C1). La única diferencia es que no se molesta al
                // servidor por enésima vez en el mismo medio minuto.
                //
                // ⚠️ DECLARADO (R2-P3-4): el `break` detiene la corrida ENTERA, no sólo esta
                // apertura, así que los movimientos de OTRAS cajas esperan hasta medio minuto de
                // más. Es deliberado y coherente con C1: una apertura sin confirmar es barrera de
                // todo lo POSTERIOR en el tiempo, y saltarse el intento no cambia el hecho —la
                // caja sigue sin existir en el servidor—, así que el backoff tiene que comportarse
                // igual que el `Reintentar` que sustituye. El coste es despreciable frente a los
                // ciclos de 15 min del sincronizador.
                if (aperturaEnBackoff(op, System.currentTimeMillis())) {
                    Log.w(TAG, "⏳ La apertura de ${original.sessionId} falló hace menos de 30 s: se espera antes de reintentar")
                    break
                }
                when (val resultado = conLaSesionDe(op) { enviarApertura(op) }) {
                    is ResultadoDeLaApertura.Adoptada -> {
                        // Codex a-código r1 #4: la llave del `OPEN` queda en el alias ANTES de sacarlo de la cola. Una apertura que
                        // encoló la app anterior no la guardaba, y sin ella sus cobros salían con el id local, que el SERVIDOR no
                        // conoce. Si el disco no la guarda, la apertura se queda en la cola y la corrida se detiene (como el backoff).
                        val ligadaA = resultado.session.id.takeIf { resultado.ligada && it != original.sessionId }
                        if (!anotarLaApertura(original.sessionId, op.localId, ligadaA)) {
                            Log.e(TAG, "❌ No se guardó la llave de la apertura de ${original.sessionId}: sigue en la cola")
                            break
                        }
                        val adoptada = resultado.session
                        // 🔴 EL RENOMBRE Y LA BARRERA SÓLO SE LEVANTAN SI LA CAJA ES MÍA. Con una
                        // caja ajena, `renombres` le ponía a lo que sigue en la cola el id de esa
                        // caja —el retiro de este cajero salía contra el arqueo de otro aparato— y
                        // quitar la barrera dejaba pasar lo demás de una caja que el servidor NO
                        // tiene y no va a tener. Lo suyo se queda esperando y lo que ya no puede
                        // viajar quedó MARCADO en [colaTrasAdoptarLaCaja], que es lo que el cajero ve.
                        if (resultado.esLaPropia) {
                            aperturasSinConfirmar -= original.sessionId
                            if (adoptada.id != original.sessionId) renombres[original.sessionId] = adoptada.id
                        } else {
                            Log.w(TAG, "🔗 La caja adoptada (${adoptada.id}) no es la de esta apertura: lo de ${original.sessionId} no viaja con su id")
                        }
                        adoptadas[original.sessionId] = adoptada
                        // hz:29f1cd57:D2 (Codex r1 #2): el disco no guardó que lo suyo ya es de la otra caja. Sin su apertura viajaría para
                        // siempre con una caja que el SERVIDOR no conoce (404): la apertura se queda y se reintenta, como con su llave.
                        if (!resultado.esLaPropia && pendientes().any { it.sessionId == original.sessionId && it.kind != "OPEN" && it.rechazadaEn == null }) {
                            Log.e(TAG, "❌ Lo de ${original.sessionId} no quedó con la caja ${adoptada.id} en el disco: su apertura sigue en la cola")
                            break
                        }
                        // La entrada se localiza por su `localId`, que el renombre no toca (M1).
                        quitar(op)
                        confirmados++
                        if (resultado.pedirLaFoto) cajasQuePidenFoto += op.cajaId ?: CAJA_PRINCIPAL
                        // 🔴 hz:29f1cd57:D2: ligada a la caja de OTRO aparato, el disco acaba de pasarle a ésa lo que se hizo con ella ya
                        // abierta ([colaTrasAdoptarLaCaja]), y `lista` lo sigue viendo de la mía: se lo saltaba y el cierre de la otra, que
                        // va después, salía antes que el retiro (faltante falso en su corte). Se vuelve a empezar con lo que dice el disco.
                        if (!resultado.esLaPropia) {
                            val quedan = pendientes().filter { it.rechazadaEn == null }
                            if (quedan.any { mismaOperacion(it, op) }) {
                                Log.e(TAG, "❌ La apertura de ${original.sessionId} no salió del disco: la corrida se detiene aquí")
                                break
                            }
                            // Codex r1 #4: lo que esta corrida ya supo de un cierre anterior (sus ventas subieron) no se pierde al empezar otra vez.
                            cierreRetenido?.let { _cierreEsperaVentas.value = it }
                            if (quedan.isNotEmpty()) return ResultadoDelReplay(adoptadas + reproducirPendientesYaConElCandado(null).adoptadas)
                        }
                    }
                    // 🔴 Una apertura RECHAZADA detiene lo posterior EN EL TIEMPO, no sólo lo
                    // suyo: el negocio se quedó sin la caja que el cajero abrió y mandar lo que
                    // viene después sería colgarlo de una caja equivocada.
                    //
                    // ⚠️ Y ESO SÓLO PASA EN LA PASADA EN QUE SE RECHAZA (hallazgo N6). En las
                    // siguientes la entrada ya está marcada, se filtró de `lista` para no
                    // reintentarla, y por tanto no vuelve a romper el bucle: lo que sigue
                    // protegiendo el dinero es `aperturasSinConfirmar`, que se siembra con las
                    // rechazadas incluidas y bloquea TODO lo de SU caja para siempre. Entradas
                    // posteriores de OTRAS cajas sí se mandan, y eso es correcto: cada una tiene
                    // su propia apertura confirmada o su propia barrera.
                    ResultadoDeLaApertura.Rechazada -> {
                        Log.w(TAG, "🛑 Apertura rechazada: la corrida se detiene aquí")
                        break
                    }
                    is ResultadoDeLaApertura.Reintentar -> {
                        // 🔴 Aquí arranca el reloj del tope de la barrera (P2-4) — pero SÓLO si el
                        // intento LLEGÓ a la red (N-P2-1, y su corrección real en R2-P2-1). Sin
                        // red no hay nada que reprochar: el servidor ni se enteró, y contar esa
                        // espera gastaba la media hora entera durante un apagón de WiFi, que es
                        // cuando la barrera más protege. El mismo intento fecha además el backoff.
                        //
                        // 🔴 Y el veredicto lo da el DESENLACE del intento
                        // ([ResultadoDeLaApertura.Reintentar.llegoALaRed]), no el monitor: con un
                        // `/open` que contesta 500, el interceptor marcaba el servidor caído
                        // durante ese mismo POST y el reloj no arrancaba NUNCA. El monitor entra
                        // sólo como pre-chequeo de que el aparato tenía red al empezar.
                        if (hayRedDelAparato() && resultado.llegoALaRed) {
                            marcarReintentoConRed(original, System.currentTimeMillis())
                        } else {
                            Log.d(TAG, "📡 La apertura no llegó al servidor (red=${hayRedDelAparato()}, llegó=${resultado.llegoALaRed}): no cuenta para el tope de la barrera")
                        }
                        Log.w(TAG, "⏸️ La apertura de ${original.sessionId} no llegó: nada posterior se manda")
                        break
                    }
                }
                continue
            }

            // hz:b258abec:D3: no se pudo reponer su fila (la base o el disco no aceptan). Mandarla la confirmaría y saldría de la cola sin
            // haberse visto en Caja. Lo posterior espera, como en un REINTENTAR.
            if (original.sinFila) {
                Log.w(TAG, "⏸️ Entrada ${original.localId} en espera: su fila todavía no está en Caja")
                break
            }
            if (original.sessionId in aperturasSinConfirmar) {
                Log.w(TAG, "⏸️ ${original.kind} de ${original.sessionId} en espera: su apertura aún no llega al server")
                continue
            }
            // 🔴 BARRERA 2 (efectivo sin red en el turno correcto, 21-oct-2026): el cierre de esta caja espera a que suban SUS
            // cobros, con tope de [PASES_DEL_CIERRE] pases con el servidor contestando. Ver [elCierreEspera]. Mientras espera, la corrida se
            // DETIENE (C1): la apertura de la caja siguiente no puede adelantársele.
            if (op.kind == "CLOSE") {
                val porSubir = cobrosPorSubirDe(op.sessionId, original)
                // 🔴 El pase se cuenta AQUÍ, en la corrida que tiene el cierre retenido de verdad y bajo su candado (Codex apps
                // r10–r11): la petición del sincronizador sólo deja la evidencia ([solicitarPaseConServidor]).
                val pases = if (porSubir > 0) pasesTrasLaPeticion(original) else original.pasesConServidor
                if (elCierreEspera(pases, porSubir)) {
                    cierreRetenido = porSubir
                    cierreQueEspera = original
                    Log.w(TAG, "⏸️ Cierre de ${op.sessionId} en espera: le faltan $porSubir venta(s) por subir ($pases/$PASES_DEL_CIERRE pases con el servidor)")
                    break
                }
                cierreRetenido = 0
                if (porSubir > 0) {
                    Log.w(TAG, "⏱️ El cierre de ${op.sessionId} ya esperó $PASES_DEL_CIERRE pases con el servidor a $porSubir venta(s): sale igual (las tardías quedan aparte con aviso)")
                }
            }
            val destino = conLaSesionDe(op) { when (op.kind) {
                // 🔴 Codex t14 r1 #3: el cierre pudo encolarse con el id PROVISIONAL justo cuando la caja recibía el suyo del servidor
                // (la cola ya se había mudado). Se manda con el id del servidor del alias, o el servidor contesta 404 y la caja real
                // se queda abierta.
                "CLOSE" -> fireApiClose(idDelServidor(op.sessionId), op).also { if (it == DestinoDeLaOperacion.RECHAZADA) marcarRechazada(op, "El servidor no aceptó el cierre de esta caja.") }
                // Codex t14 r2 #5: igual que el cierre, el movimiento sale con el id del servidor si su caja ya lo tiene.
                else -> reproducirMovimiento(op.copy(sessionId = idDelServidor(op.sessionId)))
            } }
            // Salida A (v5, r4 #1): «gaveta X cerrada» queda en el disco ANTES de sacar el cierre de la cola (200, reintento, 404 o 409,
            // con foto o sin ella): ninguna foto la vuelve a dar por abierta. Si el disco no la guardó, el cierre se queda y se reintenta.
            val cerradaGuardada = op.kind != "CLOSE" ||
                (destino != DestinoDeLaOperacion.CONFIRMADA && destino != DestinoDeLaOperacion.YA_CERRADA) ||
                cajaDelAparatoStore?.anotarCerrada(venueId, idsRelacionados(original.sessionId) + idDelServidor(op.sessionId)) != false
            if (!cerradaGuardada) {
                Log.e(TAG, "❌ El cierre de ${op.sessionId} llegó, pero «cerrada» no se guardó en el disco: sigue en la cola")
                break
            }
            when (destino) {
                DestinoDeLaOperacion.CONFIRMADA -> { quitar(op); confirmados++ }
                // Otro aparato ya la cerró: sale de la cola (no se reintenta ni atora lo que sigue). [fireApiClose] ya dejó la marca
                // durable y la caja cerrada sin firmar: 🔴 Codex t14 r1 #4, la marca (commit) va ANTES de sacar el cierre de la cola.
                DestinoDeLaOperacion.YA_CERRADA -> quitar(op)
                // 🔴 REINTENTAR detiene la corrida: lo que viene después es POSTERIOR en el tiempo
                // y mandarlo adelantaría, por ejemplo, la apertura de la caja siguiente al cierre
                // de ésta. Es exactamente C1.
                DestinoDeLaOperacion.REINTENTAR -> {
                    Log.w(TAG, "⏸️ ${op.kind} de ${op.sessionId} sin confirmar: la corrida se detiene aquí")
                    break
                }
                // Un rechazo se MARCA y se salta: queda a la vista y no detiene ni su cierre ni el turno siguiente. Sólo si el disco no
                // guardó la marca se detiene la corrida: nadie vería el aviso y el corte saldría con un faltante sin explicación.
                DestinoDeLaOperacion.RECHAZADA -> if (op.kind != "CLOSE" && pendientes().any { mismaOperacion(it, op) && it.rechazadaEn == null }) {
                    Log.e(TAG, "❌ El rechazo de ${op.kind} ${op.localId} no se guardó en el disco: la corrida se detiene aquí")
                    break
                }
            }
        }
        if (confirmados > 0) Log.d(TAG, "✅ $confirmados movimiento(s) del cajón confirmados por el server")
        // La banda se entera en el MISMO momento en que cambia el hecho, no en el siguiente ciclo.
        publicarEstadoDeLosCobros(estadoDeLosCobros(pendientes(), System.currentTimeMillis()))
        cierreRetenidoEnLaUltimaCorrida = cierreQueEspera
        // Una petición de pase para un cierre que esta corrida no retuvo (no llegó a él, ya salió, o algo vivo quedó delante) no se
        // guarda para después: el sincronizador la vuelve a pedir con evidencia nueva.
        paseSolicitado.keys.retainAll(setOfNotNull(cierreQueEspera?.let { llaveDelCierre(it) }))
        _cierreEsperaVentas.value = cierreRetenido
            ?: if (pendientes().none { it.kind == "CLOSE" && it.rechazadaEn == null }) 0 else _cierreEsperaVentas.value
        return ResultadoDelReplay(adoptadas)
    }

    /** Alias histórico (sync/VM). */
    suspend fun reproducirCierresPendientes(): ResultadoDelReplay = reproducirPendientes(null)

    /** Qué pasó con el movimiento según el servidor. Ver [clasificarRespuestaDelServer]. */
    private suspend fun reproducirMovimiento(op: PendingDrawerOp): DestinoDeLaOperacion {
        // 🔴 UN `kind` DESCONOCIDO NUNCA SE MANDA COMO RETIRO (hallazgo M3). El `else` de abajo
        // caía en `pay-out`: una versión futura que introdujera un tipo nuevo y luego se degradara
        // publicaría esa operación —el fondo de una apertura, por ejemplo— como dinero SALIENDO
        // del cajón. Se salta, se registra y se MUESTRA.
        if (op.kind != "PAY_IN" && op.kind != "PAY_OUT") {
            Log.e(TAG, "🛑 Movimiento de un tipo que esta versión no conoce: «${op.kind}». No se manda.")
            marcarRechazada(op, "Esta versión de la app no reconoce el movimiento «${op.kind}». Actualízala.")
            return DestinoDeLaOperacion.RECHAZADA
        }
        // 🔴 SIN LLAVE NO SE DESCARTA: se le pone una DETERMINISTA y se manda (P2 #6). Antes esta
        // línea decía `?: return CONFIRMADA` — un retiro de una cola vieja desaparecía sin dejar
        // rastro, y el arqueo salía con un faltante que nadie podía explicar. La cola ya viene
        // migrada por `completarLlavesLegadas`; esto cubre la entrada que llega por `ademas`.
        val localId = op.localId?.takeIf { it.isNotBlank() } ?: localIdLegado(op)
        return try {
            val request = peticionDelMovimiento(op, localId, esReenvio = true).newBuilder().conSello(selloDeLaPasadaEnCurso()).build()
            val (code, resp) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }
            // El `code` del cuerpo también aquí: un 409 `SHIFT_CLOSE_IN_PROGRESS` dura
            // milisegundos y marcarlo como rechazo definitivo perdería el movimiento.
            when (clasificarRespuestaDelServer(op.kind, code, codigoDeNegocio(resp))) {
                DestinoDeLaOperacion.CONFIRMADA -> { promoteEvent(localId, parseEventId(resp), resp); Log.d(TAG, "✅ ${op.kind} reproducido ($localId)"); DestinoDeLaOperacion.CONFIRMADA }
                DestinoDeLaOperacion.RECHAZADA -> {
                    Log.e(TAG, "🛑 ${op.kind} RECHAZADO por el server ($code): se marca para avisarle al cajero — $resp")
                    apartarRechazada(op, localId, mensajeDeRechazo(code, resp))
                    DestinoDeLaOperacion.RECHAZADA
                }
                // Cualquier otra cosa se reintenta, que es el lado conservador — quedarse
                // atorado es ruidoso, perderlo no.
                else -> { Log.w(TAG, "🔁 ${op.kind} de la caja ${op.sessionId} sin confirmar ($code); sigue en cola — $resp"); DestinoDeLaOperacion.REINTENTAR }
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ ${op.kind} sin red: ${e.message}")
            DestinoDeLaOperacion.REINTENTAR
        }
    }

    /**
     * CONFIRMADA = el server aceptó ESTE cierre (2xx; también el reintento del mismo [localId] cuya respuesta se perdió) o contestó
     * 404, como en develop. YA_CERRADA = sólo el 409 `CAJA_YA_CERRADA` (otro aparato, el panel o el cierre automático): este conteo no
     * quedó y se deja aquí la marca durable antes de volver. REINTENTAR = sin red, 5xx, o 409 porque otra terminal la está cerrando.
     */
    private suspend fun fireApiClose(sessionId: String, op: PendingDrawerOp): DestinoDeLaOperacion {
        val localId = op.localId
        return try {
            val dollars = op.amountCents / 100.0
            val requestBody = json.encodeToString(
                CloseDrawerRequest.serializer(),
                CloseDrawerRequest(
                    actualAmount = dollars, note = op.note, sessionId = sessionId, localId = localId,
                    staffId = autorParaElServidor(op.autor), firmaDelAutor = op.firma,
                ),
            ).toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("$baseUrl/close")
                .post(requestBody)
                .conSello(selloDeLaPasadaEnCurso())
                .build()
            val fotoDeAntes = fotoDeLasCopias(listOf(sessionId))

            val (code, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

            // Un 404 se confirma como en develop, con o sin llave ([clasificarRespuestaDelServer]); sólo el 409 pone YA_CERRADA.
            val destino = clasificarRespuestaDelServer("CLOSE", code, codigoDeNegocio(body))
            // hz:211a4ce9:D3: si la marca que deja la respuesta no quedó en el disco, el cierre NO sale de la cola: se queda como
            // REINTENTAR (el corte sigue «por confirmar» por el cierre en la cola), la siguiente corrida lo manda otra vez con la
            // misma llave y el servidor contesta lo mismo, y [closeSession] le dice a la cajera «No se pudo guardar el cierre».
            val marcaGuardada = when (destino) {
                DestinoDeLaOperacion.CONFIRMADA -> {
                    // Codex llave r3 #2: el 200 corto del reintento (sin importes ni movimientos) confirma el cierre, pero el corte
                    // sigue siendo la copia local, que puede no tener lo que otro aparato registró: «por confirmar» hasta /history.
                    val guardada = if (code in 200..299 && !adoptarCajaCerrada(sessionId, body, fotoDeAntes)) {
                        // W1 (prueba en la D3): el corte oficial se pide al terminar ESTA corrida de la cola, sin esperar a que la
                        // cajera vuelva a entrar a «Caja» ([pedirElHistorialSiQuedoPorConfirmar]).
                        historialTrasElCierre = true
                        marcarCortePorVerificar(sessionId)
                    } else true
                    Log.d(TAG, "✅ Cierre aceptado por el server ($sessionId, $code)")
                    guardada
                }
                DestinoDeLaOperacion.RECHAZADA -> { Log.e(TAG, "🛑 Cierre RECHAZADO por el server ($code) — $body"); true }
                DestinoDeLaOperacion.YA_CERRADA -> {
                    Log.w(TAG, "🔒 Cierre de $sessionId: el servidor dice que ya estaba cerrada ($code); sale de la cola sin firmar este conteo — $body")
                    // Codex r1 #5 y r2 #5: el corte oficial se pide al terminar ESTA corrida. La fila se corrige en cada 409 (también en el
                    // reintento de una marca que no se guardó): si en medio el historial trajo el corte oficial, vuelve con ese pedido.
                    historialTrasElCierre = true
                    cerradaSinFirmar(sessionId, sola = seCerroSolaSegun(body))
                }
                DestinoDeLaOperacion.REINTENTAR -> { Log.w(TAG, "🔁 Cierre sin confirmar ($code); sigue en cola — $body"); true }
            }
            // Salida A (A1): la foto del 200 o del 409 se guarda ANTES de que el cierre salga de la cola; sólo frena si aplicaba y el disco
            // no la guardó (una de otra caja o vieja no frena).
            val fotoGuardada = (destino != DestinoDeLaOperacion.CONFIRMADA && destino != DestinoDeLaOperacion.YA_CERRADA) ||
                guardarFotoDe(runCatching { json.decodeFromString<JsonObject>(body) }.getOrNull(), venueId, OrigenDeLaFoto.ACUSE)
            when {
                // Codex r1 #2: un 5xx o un «la está cerrando otra» no dicen nada de la marca: lo que ya se sabía sigue igual.
                destino == DestinoDeLaOperacion.REINTENTAR -> destino
                !fotoGuardada -> {
                    Log.e(TAG, "❌ El cierre de $sessionId llegó ($code), pero su foto no se guardó en el disco: sigue en la cola")
                    DestinoDeLaOperacion.REINTENTAR
                }
                // Codex r2 #2: un rechazo (403…) tampoco guarda la marca que falta: sólo el 409 o el 2xx con su marca en disco.
                destino == DestinoDeLaOperacion.RECHAZADA -> destino
                marcaGuardada -> {
                    marcasDeCierres.computeIfPresent(sessionId) { _, _ -> MarcaDelCierre.GUARDADA_DESPUES }
                    destino
                }
                else -> {
                    marcasDeCierres[sessionId] = MarcaDelCierre.SIN_GUARDAR
                    Log.e(TAG, "❌ El cierre de $sessionId llegó ($code), pero su marca no se guardó en el disco: sigue en la cola")
                    DestinoDeLaOperacion.REINTENTAR
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ API close session error: ${e.message}")
            DestinoDeLaOperacion.REINTENTAR
        }
    }

    /** `corte.cierreAutomatico` del 409 `CAJA_YA_CERRADA`: la cerró el cierre automático del SERVIDOR. Un 404 no trae corte. */
    private fun seCerroSolaSegun(body: String): Boolean = try {
        (json.decodeFromString<JsonObject>(body)["corte"] as? JsonObject)?.get("cierreAutomatico")?.jsonPrimitive?.booleanOrNull == true
    } catch (_: Exception) {
        false
    }

    /** El id con el que viaja una operación de la cola: el del servidor si su caja ya tiene alias (Codex t14 r1 #3, r2 #3 y #5). */
    private fun idDelServidor(sessionId: String, sucursal: String = venueId): String =
        aliasDeCajas(sucursal).firstOrNull { it.local == sessionId }?.servidor ?: sessionId

    /**
     * 🔴 La respuesta del cierre trae la caja ENTERA como la cerró el servidor — con los
     * movimientos que sólo él escribió (el egreso de un reembolso hecho desde el dashboard, la venta
     * en efectivo cobrada en la terminal) y la diferencia que firmó. Antes se tiraba, y el corte que
     * se pintaba e imprimía salía de la copia local: Testarudo, 28-sep-2026, «Faltante $145» en la
     * tablet contra $0.00 en el servidor.
     *
     * Sólo se adopta la caja que se mandó a cerrar: una respuesta con otra caja mezclaría
     * movimientos ajenos. Si algo falla aquí el cierre sigue confirmado (ya lo aceptó el servidor);
     * el corte se queda con la copia local, que es el comportamiento de antes.
     */
    /** `true` = el corte quedó tomado del servidor; `false` = la respuesta no traía la caja (el 200 corto del reintento) o falló. */
    private suspend fun adoptarCajaCerrada(sessionId: String, body: String, fotoDeAntes: FotoDeLasCopias): Boolean = try {
        val caja = parseSessionEnvelope(json.decodeFromString<JsonObject>(body))
        val id = caja?.get("id")?.jsonPrimitive?.contentOrNull
        if (caja == null || id != sessionId || caja["status"]?.jsonPrimitive?.contentOrNull != CashDrawerStatus.CLOSED.name) {
            Log.w(TAG, "⚠️ El cierre de $sessionId no trajo la caja ($id): el corte queda por confirmar")
            false
        } else {
            adoptServerSession(caja, fotoDeAntes = fotoDeAntes, cajaSiNoLaDice = dao.getSession(sessionId)?.cajaId)
            // Codex v12 clientes r1 #3: el corte recién firmado por un SERVIDOR de D1 ya cuenta como firmado, sin esperar al historial.
            guardarLlegoDespues(venueId, mapOf(sessionId to llegoDespuesDe(caja)))
            Log.d(TAG, "✅ Corte de $sessionId tomado del servidor")
            true
        }
    } catch (e: Exception) {
        Log.e(TAG, "❌ No se pudo adoptar la caja cerrada $sessionId: ${e.message}")
        false
    }

    // MARK: - Events & Computation

    suspend fun getEvents(sessionId: String): List<CashDrawerEventEntity> {
        return dao.getSessionEvents(sessionId)
    }

    suspend fun getSession(sessionId: String): CashDrawerSessionEntity? = dao.getSession(sessionId)

    /**
     * ¿Este aparato contó esta caja, pero su conteo no se guardó porque ya estaba cerrada? (hz:de3ca3e4:D1) Sí sólo si el SERVIDOR
     * contestó [DestinoDeLaOperacion.YA_CERRADA] a su cierre (otro aparato, el panel o el cierre automático: [seCerroSola]). Lee la
     * marca durable ([CajaYaCerrada]), no la fila de Room, que el historial reescribe. D6 lo usa para no pedir que se retire nada.
     * Acepta el id local o el del servidor (alias).
     */
    fun laCerroOtroAparato(sessionId: String): Boolean {
        val ids = idsRelacionados(sessionId)
        return cajasYaCerradas().any { it.sessionId in ids }
    }

    /** La caja con la marca de [laCerroOtroAparato] la cerró el cierre AUTOMÁTICO del servidor, no otro aparato. */
    fun seCerroSola(sessionId: String): Boolean {
        val ids = idsRelacionados(sessionId)
        return cajasYaCerradas().any { it.sessionId in ids && it.sola }
    }

    /**
     * Las cajas con un «Tu conteo no se guardó» que nadie ha visto todavía (hz:de3ca3e4:D1). Leerlas NO las marca: eso lo hace
     * [marcarAvisoVisto], cuando la pantalla de verdad lo enseñó.
     */
    fun avisosDeCajaYaCerradaSinVer(): List<String> = cajasYaCerradas().filterNot { it.visto }.map { it.sessionId }

    /** El cajero ya vio el aviso de ESTA caja (tocó «Entendido»). Sólo ésa: las demás siguen pendientes. */
    fun marcarAvisoVisto(sessionId: String) = synchronized(candadoDeLaCola) {
        val ids = idsRelacionados(sessionId)
        val lista = cajasYaCerradas()
        if (lista.any { it.sessionId in ids && !it.visto }) guardarCajasYaCerradas(lista.map { if (it.sessionId in ids) it.copy(visto = true) else it })
    }

    /** La caja [sessionId] y su caja del servidor, si nació sin red y ya tiene alias. */
    private fun idsDeLaCaja(sessionId: String): List<String> =
        listOf(sessionId) + aliasDeCajas().filter { it.local == sessionId }.mapNotNull { it.servidor }

    /** [idsDeLaCaja] y además los ids locales de los que [sessionId] es el del servidor: los dos lados del alias. */
    private fun idsRelacionados(sessionId: String): Set<String> =
        idsDeLaCaja(sessionId).toSet() + aliasDeCajas().filter { it.servidor == sessionId }.map { it.local }

    /**
     * hz:ae1ef5f1:D7: el SERVIDOR contestó que ligó esta apertura a la caja de otro aparato ([AliasDeCaja.ligada]). Se decide por esa
     * respuesta, no por la falta de alias: tampoco lo tienen las cajas de versiones viejas ni los alias podados, y ésas sí existen allá.
     */
    private fun nuncaQuedoRegistrada(sessionId: String): Boolean =
        aliasDeCajas().any { it.local == sessionId && it.servidor == null && it.ligada != null }

    /** El servidor rechazó el CIERRE de esta caja (403…): la fila quedó cerrada en el aparato, pero ese conteo no es el cierre (D6). */
    fun cierreRechazado(sessionId: String): Boolean =
        pendientes().any { it.kind == "CLOSE" && it.rechazadaEn != null && it.sessionId in idsRelacionados(sessionId) }

    /** Bajo el candado de los escritores, como [pendientesDe] (Codex r1 #1). */
    private fun cajasYaCerradas(): List<CajaYaCerrada> = synchronized(candadoDeLaCola) {
        try {
            secureStorage.drawerClosedElsewhereJson(venueId)?.takeIf { it.isNotBlank() }
                ?.let { json.decodeFromString(ListSerializer(CajaYaCerrada.serializer()), it) } ?: emptyList()
        } catch (e: Exception) {
            Log.e(TAG, "❌ Marcas de cajas ya cerradas ilegibles: ${e.message}")
            emptyList()
        }
    }

    /** `false` = el disco no guardó la marca (hz:211a4ce9:D3). */
    private fun guardarCajasYaCerradas(lista: List<CajaYaCerrada>): Boolean {
        val guardada = runCatching {
            secureStorage.setDrawerClosedElsewhereJson(
                venueId,
                if (lista.isEmpty()) null else json.encodeToString(ListSerializer(CajaYaCerrada.serializer()), lista.takeLast(TOPE_DE_CAJAS_YA_CERRADAS)),
            )
        }.onFailure { Log.e(TAG, "❌ La marca de «ya estaba cerrada» no se guardó en el disco: ${it.message}") }.isSuccess
        avisarCambio()
        return guardada
    }

    /**
     * Sube con cada cambio del cajón que escribe este repositorio: la cola, las marcas, los alias, una fusión o una sincronización.
     * La pantalla de Caja lo observa para el aviso de «Tu conteo no se guardó» (Codex llave r3 #5), y [corte] e [historial] lo
     * juntan con los cambios de Room.
     */
    private val _cambiosDelCajon = MutableStateFlow(0)
    val cambiosDelCajon: StateFlow<Int> = _cambiosDelCajon.asStateFlow()

    private fun avisarCambio() {
        _cambiosDelCajon.update { it + 1 }
        alCambiarLaCola?.invoke()
    }

    /** Lo que cambia en las tablas del cajón, lo escriba quien lo escriba (en las pruebas no hay base: sólo [cambiosDelCajon]). */
    private val cambiosEnRoom: Flow<Unit> =
        database?.invalidationTracker?.createFlow("cash_drawer_sessions", "cash_drawer_events")?.map { } ?: emptyFlow()

    private fun alCambiar(): Flow<Unit> = merge(cambiosDelCajon.map { }, cambiosEnRoom).conflate()

    // MARK: - El corte, de UNA sola fuente (Codex llave r4 #3, #5 y #6; hz:de3ca3e4:D1)

    /**
     * Qué dice el corte de una caja: lo decide [estadoDelCorte] y nadie más.
     *
     * [porConfirmar]: el corte oficial del servidor todavía no llega (un cierre en la cola, el 200 corto del reintento o la marca
     * de «ya estaba cerrada» sin el historial): el corte es el conteo local y no acusa sobrante ni faltante.
     *
     * [rechazado]: está «por confirmar» sólo porque el SERVIDOR contestó que no a ese cierre (hz:ae1ef5f1:D6).
     *
     * [noRegistrada]: el SERVIDOR no conoce esta caja ni la va a conocer ([nuncaQuedoRegistrada], hz:ae1ef5f1:D7).
     */
    data class EstadoDelCorte(
        val porConfirmar: Boolean,
        val textoSinConteo: String,
        val conteoNoGuardado: String?,
        val rechazado: Boolean = false,
        val noRegistrada: Boolean = false,
    )

    /** La caja, sus movimientos y su [EstadoDelCorte], leídos juntos: lo que enseñan la hoja del cierre, el detalle y el papel. */
    data class CorteDeLaCaja(
        val caja: CashDrawerSessionEntity,
        val movimientos: List<CashDrawerEventEntity>,
        val estado: EstadoDelCorte,
        /** Lo que el SERVIDOR registró después de firmar este corte (plan v12 §5, B9). `null` = no lo dijo (servidor viejo o sin leer). */
        val llegoDespues: LoQueLlegoDespues? = null,
        /** [LlegoDespuesGuardado.fueraDelHistorial]: el último historial ya no trajo esta caja. */
        val fueraDelHistorial: Boolean = false,
    ) {
        /**
         * El SERVIDOR ya firmó este corte: ningún cierre en la cola ni «por verificar», y la fila trae su conteo y su diferencia. Sólo
         * entonces se pintan sus cifras y la frase «Este corte ya no cambia…» (plan v12 §9, B5).
         *
         * Codex v12 clientes r1 #3: y sólo con un SERVIDOR que de verdad firma. El de D1 manda `totalLlegoDespues` en todo corte cerrado
         * (aunque sea 0); uno viejo no lo manda y todavía puede recalcular la diferencia. Esa marca es [llegoDespues] (guardado en el
         * disco con la caja, vale sin red): sin ella, el corte se ve como antes de D1.
         */
        val firmaDelServidor: Boolean
            get() = !estado.porConfirmar && caja.status == CashDrawerStatus.CLOSED.name &&
                caja.actualAmountCents != null && caja.overShortCents != null && llegoDespues != null

        /** Firmado, pero el último historial ya no lo trajo: lo que le llegue tarde sólo se ve en el panel ([LlegoDespues.LINEA_DEL_PANEL]). */
        val llegoDespuesEnElPanel: Boolean get() = firmaDelServidor && fueraDelHistorial
    }

    /** Una tarjeta del historial: la caja y su [EstadoDelCorte] (la tarjeta no enseña movimientos). */
    data class CajaCerrada(val caja: CashDrawerSessionEntity, val estado: EstadoDelCorte)

    /**
     * La regla única. Si ya llegó el corte oficial (el historial del servidor quitó la marca de «por verificar» y no hay cierre en la
     * cola), la fila y sus movimientos son los del servidor. Si no, son el conteo local, «por confirmar».
     */
    private fun estadoDelCorte(caja: CashDrawerSessionEntity, cola: List<PendingDrawerOp>, marcas: List<CajaYaCerrada>, porVerificar: List<String>): EstadoDelCorte {
        val ids = idsRelacionados(caja.id)
        val marca = marcas.firstOrNull { it.sessionId in ids }
        // hz:ae1ef5f1:D6: un cierre rechazado sólo habla mientras la fila siga siendo la de ESE cierre ([cerrarEnLocalSegun] le pone su
        // hora). Si ya es otra (se volvió a cerrar, o la cerró otro aparato y llegó el historial), el «no» viejo no dice nada de ella.
        val cierres = cola.filter { it.kind == "CLOSE" && it.sessionId in ids && (it.rechazadaEn == null || it.at == caja.closedAt) }
        val noRegistrada = nuncaQuedoRegistrada(caja.id)
        return EstadoDelCorte(
            // hz:ae1ef5f1:D7: sin cierre en la cola («Ya lo vi») tampoco es un corte firmado: no acusa faltante ni sobrante.
            porConfirmar = cierres.isNotEmpty() || porVerificar.any { it in ids } || noRegistrada,
            // Opus r1 #1: si el servidor no conoce la caja, su cierre se marcó sin mandarse ([colaTrasAdoptarLaCaja]): no lo rechazó, y la
            // que sale abierta es la de otro aparato.
            rechazado = cierres.isNotEmpty() && cierres.all { it.rechazadaEn != null } && laConoceElServidor(caja.id),
            textoSinConteo = CorteTicketBuilder.textoSinConteo(marca != null && !marca.sola),
            conteoNoGuardado = marca?.let { CorteTicketBuilder.conteoNoGuardado(it.sola) },
            noRegistrada = noRegistrada,
        )
    }

    /** El corte de [sessionId] (por alias: la fila del servidor si ya existe). `null` = la caja no está en el aparato. */
    suspend fun corteDe(sessionId: String): CorteDeLaCaja? {
        // Codex llave r4 #5 y D6 (hz:7790b122:D6): quien escribe pone la fila ANTES que las marcas. Aquí se leen las marcas PRIMERO y
        // la fila después: si se ve una marca, la fila ya viene con ella (nunca «la cerró otro aparato» con el conteo descartado).
        val cola = pendientes()
        val marcas = cajasYaCerradas()
        val porVerificar = cortesPorVerificarGuardados()
        val llegados = llegoDespuesGuardado()
        val caja = filaDeLaCaja(sessionId) ?: return null
        val ids = idsRelacionados(caja.id)
        val guardado = llegados.entries.firstOrNull { it.key in ids }?.value
        val movimientos = dao.getSessionEvents(caja.id)
        return CorteDeLaCaja(
            caja = caja,
            // Plan v12 §5: un movimiento que el SERVIDOR dejó fuera del corte firmado (llegó después) no va dentro del corte, aunque
            // esté en Room: un retiro de este aparato que se confirmó tarde sale en «Llegó después».
            movimientos = guardado?.let { g -> movimientos.filterNot { g.quedoFuera(it) } } ?: movimientos,
            estado = estadoDelCorte(caja, cola, marcas, porVerificar),
            llegoDespues = guardado?.bloque,
            fueraDelHistorial = guardado?.fueraDelHistorial == true,
        )
    }

    /** [corteDe], vivo: cambia cuando cambia la fila, sus movimientos, la cola o las marcas. */
    fun corte(sessionId: String): Flow<CorteDeLaCaja?> = alCambiar().map { corteDe(sessionId) }.distinctUntilChanged()

    /** Las cajas cerradas de la sucursal, con su [EstadoDelCorte], en una lectura de la cola y de las marcas. */
    suspend fun cajasCerradas(): List<CajaCerrada> {
        val cola = pendientes()
        val marcas = cajasYaCerradas()
        val porVerificar = cortesPorVerificarGuardados()
        return dao.getClosedSessions(venueId).map { CajaCerrada(it, estadoDelCorte(it, cola, marcas, porVerificar)) }
    }

    /** [cajasCerradas], vivo. */
    fun historial(): Flow<List<CajaCerrada>> = alCambiar().map { cajasCerradas() }.distinctUntilChanged()

    // MARK: - «Llegó después» y aparatos sin conectar (hz:de3ca3e4:D1, plan v12 §5, §9 y B9)

    /** Lo guardado por caja cerrada, POR VENUE: id de la caja del SERVIDOR → bloque (aparte de Room; sin red se reimprime con él). */
    // ponytail: se lee y se escribe el mapa entero de la sucursal. Medido (r3 B7): 446 bytes un corte promedio, 921 KB con 1,000 cortes
    // de 30 movimientos (p90 de producción; ~3 años del negocio con más cierres). Si algún día pesa, la salida es una fila por corte.
    private fun llegoDespuesGuardado(sucursal: String = venueId): Map<String, LlegoDespuesGuardado> = synchronized(candadoDeLaCola) {
        try {
            secureStorage.drawerLlegoDespuesJson(sucursal)?.takeIf { it.isNotBlank() }
                ?.let { json.decodeFromString(MAPA_DE_LLEGO_DESPUES, it) } ?: emptyMap()
        } catch (e: Exception) {
            Log.e(TAG, "❌ «Llegó después» ilegible: ${e.message}")
            emptyMap()
        }
    }

    /**
     * Suma [nuevos] a lo guardado (los nuevos ganan; `null` = el SERVIDOR ya no lo manda y se borra). Codex v12 clientes r2 B4: sin
     * recorte; con [delHistorial], un bloque sólo se va cuando ya no está la fila de su caja. Codex v12 clientes r3 B4: la poda y toda
     * escritura del bloque van bajo [candadoDelLlegoDespues], y las filas vigentes se leen DENTRO, justo antes de filtrar: el bloque de un
     * corte que se cerró mientras llegaba el historial ya tiene su fila en la lista. Con [delHistorial], además, lo guardado que este
     * historial no trajo queda [LlegoDespuesGuardado.fueraDelHistorial]. Nunca lanza.
     */
    private suspend fun guardarLlegoDespues(sucursal: String, nuevos: Map<String, LlegoDespuesGuardado?>, delHistorial: Boolean = false) {
        candadoDelLlegoDespues.withLock {
            val vigentes = if (delHistorial) dao.idsDeCajasNoAbiertas(sucursal).flatMap { idsRelacionados(it) }.toSet() else null
            synchronized(candadoDeLaCola) {
                val antes = llegoDespuesGuardado(sucursal)
                val todo = LinkedHashMap(antes)
                nuevos.forEach { (id, g) -> todo.remove(id); if (g != null) todo[id] = g }
                if (vigentes != null) todo.keys.retainAll(vigentes)
                if (delHistorial) todo.keys.filter { it !in nuevos }.forEach { todo[it] = todo.getValue(it).copy(fueraDelHistorial = true) }
                if (todo == antes) return
                runCatching { secureStorage.setDrawerLlegoDespuesJson(sucursal, json.encodeToString(MAPA_DE_LLEGO_DESPUES, todo)) }
                    .onFailure { Log.e(TAG, "❌ «Llegó después» no se guardó en el disco: ${it.message}") }
            }
        }
        avisarCambio()
    }

    private val candadoDelLlegoDespues = Mutex()

    /** El bloque de una caja cerrada del SERVIDOR con los movimientos que SÍ firmó. `null` = servidor de antes de D1 (sin la clave). */
    private fun llegoDespuesDe(sesion: JsonObject): LlegoDespuesGuardado? = LlegoDespues.leer(sesion)?.let { bloque ->
        LlegoDespuesGuardado(
            bloque,
            (sesion["events"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull },
        )
    }

    /**
     * Una página de «Llegó después» de [sessionId] desde [cursor] (B9: `GET /history?sesionId=&llegoDespuesCursor=`). Codex v12 clientes
     * r4 B1: sólo la LEE; no guarda nada. Lo guardado (total, diferencia) lo escriben el historial y el cierre; la pantalla pega estos
     * renglones en memoria ([LlegoDespues.enPantalla]). `null` = sin red, sin respuesta o la sucursal cambió. Nunca lanza.
     */
    suspend fun paginaDeLlegoDespues(sessionId: String, cursor: String): LoQueLlegoDespues? = runCatching {
        val sucursal = venueId
        val caja = filaDeLaCaja(sessionId) ?: return@runCatching null
        val llave = llegoDespuesGuardado(sucursal).keys.firstOrNull { it in idsRelacionados(caja.id) } ?: return@runCatching null
        val request = Request.Builder()
            .url(
                "${baseUrlDe(sucursal)}/history".toHttpUrl().newBuilder()
                    .addQueryParameter("sesionId", llave)
                    .addQueryParameter("llegoDespuesCursor", cursor)
                    .build(),
            )
            .get()
            .build()
        val (code, body) = withContext(Dispatchers.IO) { client.leerConTope(request).use { it.code to (it.body?.string() ?: "") } }
        if (code !in 200..299 || body.isBlank() || venueId != sucursal) return@runCatching null
        json.parseToJsonElement(body).jsonObject["sessions"]?.jsonArray
            ?.firstOrNull { (it as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull == llave }?.jsonObject
            ?.let { LlegoDespues.leer(it) }
    }.getOrNull()

    /**
     * Plan v12 §9: las otras cajas POS calladas que dice el SERVIDOR (`/current.aparatosSinConectar`), ya como «Última actividad de
     * Barra: 20:45», para la hoja de «Cerrar caja». Informativo: si la lectura falla, tarda o no trae el campo, lista vacía. Nunca lanza.
     */
    suspend fun aparatosSinConectar(): List<String> = runCatching {
        val sucursal = venueId
        if (sucursal.isBlank() || enNinguna()) return@runCatching emptyList()
        val request = Request.Builder()
            .url("${baseUrlDe(sucursal)}/current".toHttpUrl().newBuilder().addQueryParameter("caja", cajaActual() ?: CAJA_PRINCIPAL).build())
            .get()
            .build()
        val (code, body) = withContext(Dispatchers.IO) {
            client.newCall(request).apply { timeout().timeout(TOPE_ANTES_DE_ABRIR_S, TimeUnit.SECONDS) }.execute()
                .use { it.code to (it.body?.string() ?: "") }
        }
        if (code !in 200..299 || body.isBlank()) return@runCatching emptyList()
        LlegoDespues.leerAparatosSinConectar(json.parseToJsonElement(body).jsonObject)
    }.getOrDefault(emptyList())

    // MARK: - Cortes por confirmar tras el 200 corto (Codex llave r3 #2)

    /** Bajo el candado de los escritores, como [pendientesDe] (Codex r1 #1). */
    private fun cortesPorVerificarGuardados(): List<String> = synchronized(candadoDeLaCola) {
        try {
            secureStorage.drawerCortesPorVerificarJson(venueId)?.takeIf { it.isNotBlank() }
                ?.let { json.decodeFromString(ListSerializer(String.serializer()), it) } ?: emptyList()
        } catch (e: Exception) {
            Log.e(TAG, "❌ Cortes por confirmar ilegibles: ${e.message}")
            emptyList()
        }
    }

    /** `false` = el disco no guardó la lista (hz:211a4ce9:D3). */
    private fun guardarCortesPorVerificar(lista: List<String>): Boolean {
        val guardada = runCatching {
            secureStorage.setDrawerCortesPorVerificarJson(
                venueId,
                if (lista.isEmpty()) null else json.encodeToString(ListSerializer(String.serializer()), lista.takeLast(TOPE_DE_CAJAS_YA_CERRADAS)),
            )
        }.onFailure { Log.e(TAG, "❌ El corte «por confirmar» no se guardó en el disco: ${it.message}") }.isSuccess
        avisarCambio()
        return guardada
    }

    /** `false` = la marca no quedó en el disco (hz:211a4ce9:D3). */
    private fun marcarCortePorVerificar(sessionId: String): Boolean = synchronized(candadoDeLaCola) {
        val lista = cortesPorVerificarGuardados()
        sessionId in lista || guardarCortesPorVerificar(lista + sessionId)
    }

    private fun quitarCortePorVerificar(sessionId: String) = synchronized(candadoDeLaCola) {
        val ids = idsRelacionados(sessionId)
        val lista = cortesPorVerificarGuardados()
        if (lista.any { it in ids }) guardarCortesPorVerificar(lista.filterNot { it in ids })
    }


    /** Anota que otro aparato ya había cerrado [sessionId] (sin ver). Una sola marca por caja. `false` = no quedó en el disco. */
    private fun registrarYaCerrada(sessionId: String, sola: Boolean): Boolean = synchronized(candadoDeLaCola) {
        val lista = cajasYaCerradas()
        lista.any { it.sessionId == sessionId } || guardarCajasYaCerradas(lista + CajaYaCerrada(sessionId, System.currentTimeMillis(), sola = sola))
    }

    /**
     * El servidor contestó que la caja ya estaba cerrada ([DestinoDeLaOperacion.YA_CERRADA]): queda cerrada aquí, pero sin el conteo
     * de este aparato como si el servidor lo hubiera aceptado. El conteo sigue en su evento CLOSE local, como evidencia.
     */
    private suspend fun cerradaSinFirmar(sessionId: String, sola: Boolean): Boolean {
        // Codex llave r4 #5: la fila va ANTES que las marcas, que son las que despiertan la pantalla: quien relee al ver la marca ya
        // encuentra la fila sin este conteo. Si el proceso muere entre las dos, el cierre sigue en la cola y el 409 vuelve a llegar.
        enTransaccion {
            val fila = idsRelacionados(sessionId).firstNotNullOfOrNull { dao.getSession(it) } ?: return@enTransaccion
            dao.updateSession(
                fila.copy(
                    status = CashDrawerStatus.CLOSED.name,
                    closedAt = fila.closedAt ?: System.currentTimeMillis(),
                    actualAmountCents = null,
                    overShortCents = null,
                    closingNote = if (sola) NOTA_SE_CERRO_SOLA else NOTA_CERRADA_EN_OTRO_APARATO,
                ),
            )
        }
        // Sin el corte oficial (el conteo del otro aparato), el corte queda «por confirmar» hasta que lo traiga el historial.
        // hz:211a4ce9:D3: las dos se intentan aunque la primera falle, y quien llama sabe si quedaron en el disco.
        val porVerificar = marcarCortePorVerificar(sessionId)
        val marca = registrarYaCerrada(sessionId, sola)
        Log.w(TAG, "🔒 La caja $sessionId ya estaba cerrada (sola=$sola): este conteo no se guardó en el servidor")
        return porVerificar && marca
    }

    suspend fun computeExpectedAmount(sessionId: String, startingAmountCents: Int): Int {
        val cashSales = dao.sumEventsByType(sessionId, CashDrawerEventType.CASH_SALE.name)
        val payIns = dao.sumEventsByType(sessionId, CashDrawerEventType.PAY_IN.name)
        val payOuts = dao.sumEventsByType(sessionId, CashDrawerEventType.PAY_OUT.name)
        return startingAmountCents + cashSales + payIns - payOuts
    }

    // MARK: - API Response Parsing Helpers

    /**
     * Visible para test: el server manda `null` explícito en los campos opcionales
     * y `jsonPrimitive.content` los convierte en la CADENA "null" — que luego se
     * pinta tal cual en pantalla. Pasó con la nota de cierre en el historial.
     */
    /** La sucursal que el servidor dice de esta caja; null si no la manda (servidor de antes). */
    private fun sucursalDe(obj: JsonObject): String? = obj["venueId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    /** ¿La caja es de [sucursal]? Sin el dato del servidor se da por buena: es la respuesta a lo que se pidió para esa sucursal. */
    private fun esDeLaSucursal(obj: JsonObject, sucursal: String): Boolean = sucursalDe(obj).let { it == null || it == sucursal }

    /**
     * [sucursalPedida]: la sucursal para la que se pidió esta caja. 🔴 La caja se guarda con la sucursal que dice el SERVIDOR
     * y, si no la manda, con la pedida — nunca con «la activa al parsear», que puede haber cambiado mientras llegaba la
     * respuesta (hz:ddfcd1d0:D2).
     */
    internal fun parseSessionFromApi(
        obj: JsonObject,
        sucursalPedida: String = venueId,
        /**
         * Varias cajas (hz:de3ca3e4:D1): la caja si el objeto no trae `cashRegisterId` (la de `/current?caja=`, la de la apertura, o
         * la que la fila ya tenía). Sin ella, la principal: un SERVIDOR viejo sólo tiene la principal. Si el campo viene (aunque sea
         * null), manda el campo.
         */
        cajaSiNoLaDice: String? = null,
    ): CashDrawerSessionEntity {
        val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: UUID.randomUUID().toString()
        // 🔴 `doubleOrNull`, NUNCA `double`.
        //
        // `jsonPrimitive.double` sobre un JSON null intenta convertir el TEXTO
        // "null" y revienta con NumberFormatException. En una sesión ABIERTA,
        // `actualAmount` y `overShort` son nulos por definición —el dinero aún no
        // se ha contado— así que la sesión en curso del server NUNCA se parseaba:
        // "Parse current session error: For input string: \"null\"" en el log, y
        // la caja abierta en otro dispositivo era invisible para este. El
        // historial sí entraba, porque sus sesiones están cerradas y traen cifra.
        val startingDollars = obj["startingAmount"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        val actualDollars = obj["actualAmount"]?.jsonPrimitive?.doubleOrNull
        val overShortDollars = (obj["overShort"] ?: obj["overShortAmount"])?.jsonPrimitive?.doubleOrNull
        val status = obj["status"]?.jsonPrimitive?.contentOrNull ?: CashDrawerStatus.OPEN.name

        return CashDrawerSessionEntity(
            id = id,
            venueId = sucursalDe(obj) ?: sucursalPedida,
            deviceName = obj["deviceName"]?.jsonPrimitive?.contentOrNull,
            openedByStaffId = obj["openedByStaffId"]?.jsonPrimitive?.contentOrNull ?: "",
            openedByName = obj["openedByName"]?.jsonPrimitive?.contentOrNull ?: "",
            openedAt = parseTimestamp(obj["openedAt"]?.jsonPrimitive?.contentOrNull),
            startingAmountCents = (startingDollars * 100).roundToInt(),
            closedByStaffId = obj["closedByStaffId"]?.jsonPrimitive?.contentOrNull,
            closedByName = obj["closedByName"]?.jsonPrimitive?.contentOrNull,
            closedAt = obj["closedAt"]?.jsonPrimitive?.contentOrNull?.let { parseTimestamp(it) },
            actualAmountCents = actualDollars?.let { (it * 100).roundToInt() },
            overShortCents = overShortDollars?.let { (it * 100).roundToInt() },
            closingNote = obj["closingNote"]?.jsonPrimitive?.contentOrNull,
            status = status,
            cajaId = if (obj.containsKey("cashRegisterId")) obj["cashRegisterId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } else cajaSiNoLaDice,
        )
    }

    /** [sucursal]: la de la caja del movimiento (un movimiento es de la sucursal de su caja, no de la activa al parsear). */
    private fun parseEventFromApi(obj: JsonObject, sessionId: String, sucursal: String = venueId): CashDrawerEventEntity {
        val amountDollars = obj["amount"]?.jsonPrimitive?.doubleOrNull ?: 0.0

        return CashDrawerEventEntity(
            id = obj["id"]?.jsonPrimitive?.contentOrNull ?: UUID.randomUUID().toString(),
            sessionId = sessionId,
            venueId = sucursal,
            type = obj["type"]?.jsonPrimitive?.contentOrNull ?: "",
            amountCents = (amountDollars * 100).roundToInt(),
            note = obj["note"]?.jsonPrimitive?.contentOrNull,
            staffId = obj["staffId"]?.jsonPrimitive?.contentOrNull ?: "",
            staffName = obj["staffName"]?.jsonPrimitive?.contentOrNull ?: "",
            orderId = obj["orderId"]?.jsonPrimitive?.contentOrNull,
            createdAt = parseTimestamp(obj["createdAt"]?.jsonPrimitive?.contentOrNull),
            // Redondeo de efectivo: la parte del CASH_SALE que es ajuste de caja (pesos con signo, número o texto «"0.08"»). Sin el
            // campo (servidor de antes), 0: la copia del servidor conserva lo que trae y el corte separa la venta exacta del redondeo.
            roundingCents = obj["cashRoundingAmount"]?.jsonPrimitive?.doubleOrNull?.let { (it * 100).roundToInt() } ?: 0,
            // Codex POS r3 #2 (D23): la llave del cobro de la venta. El campo presente (aunque con `null`, una liquidación del
            // DASHBOARD) = el SERVIDOR sabe de quién es; ausente (servidor viejo, pago que no pudo leer) = no se sabe: se parea por importe.
            paymentIdempotencyKey = obj[CAMPO_LLAVE_DEL_COBRO]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            paymentKeyKnown = obj.containsKey(CAMPO_LLAVE_DEL_COBRO),
            horaDelCobro = parseTimestampOrNull(obj["horaDelCobro"]?.jsonPrimitive?.contentOrNull),
        )
    }

    companion object {
        /**
         * Ronda final (B): el id del movimiento de cajón de la venta en efectivo del cobro [llave]. Determinista (UUID v3 de la
         * llave): con forma de UUID como los demás ids locales, y el `/sync` del servidor descarta el `CASH_SALE` del cliente.
         */
        internal fun idDeLaVentaEnEfectivo(llave: String): String =
            UUID.nameUUIDFromBytes("CASH_SALE:$llave".toByteArray(Charsets.UTF_8)).toString()

        /** D23: el campo de la venta del servidor con la llave del cobro que la originó (`Payment.idempotencyKey`). */
        internal const val CAMPO_LLAVE_DEL_COBRO = "paymentIdempotencyKey"

        /**
         * Codex POS r5 #3 y final #1: la bandera de la sesión (hermana de `events`) cuando al SERVIDOR le falló la consulta de las llaves.
         * Esa lectura se trata como una que falló ([LecturaSinLlaves]): nada se adopta y se espera la siguiente buena.
         */
        internal const val CAMPO_LLAVES_NO_DISPONIBLES = "paymentKeysUnavailable"

        internal fun traeLlavesNoDisponibles(sesion: JsonObject): Boolean =
            sesion[CAMPO_LLAVES_NO_DISPONIBLES]?.jsonPrimitive?.booleanOrNull == true

        /**
         * D23: ¿esta fila del cajón es la copia de un cobro, `idDeLaVentaEnEfectivo(K)`? Esos ids son UUID versión 3 (`nameUUIDFromBytes`)
         * y ningún otro movimiento del cajón la usa: los locales sin llave son versión 4 y los del servidor, cuid.
         */
        internal fun esCopiaDeUnCobro(id: String): Boolean = runCatching { UUID.fromString(id).version() == 3 }.getOrDefault(false)

        /**
         * 🔴 Tipos que el SERVER escribe POR SU CUENTA, y de los que esta app sólo
         * guarda una copia provisional para pintar la pantalla al instante.
         *
         * - `OPEN`: lo crea `cash-drawer.mobile.service.openSession` junto con la caja.
         * - `CASH_SALE`: lo crea `shared/cashDrawerPosting.postCashSaleToDrawer` al
         *   cobrar, y el endpoint `/cash-drawer/sync` **descarta** el que manda el
         *   cliente. O sea que el del server existe siempre y el local es, por
         *   definición, la misma venta con otro id.
         *
         * Cuando el sync trae la lista confirmada, las copias locales de estos tipos
         * se borran: si no, la MISMA venta suma dos veces y el cajón inventa un
         * sobrante — el mismo defecto del reembolso duplicado (commit `3acc7bb`),
         * pero al revés.
         *
         * `PAY_IN`/`PAY_OUT` NO van aquí: los escribe el cliente y uno registrado sin
         * red todavía no existe en el server. Borrarlo le inventaría al cajero un
         * faltante. Ésos se reconcilian por identidad, en [promoteEvent].
         */
        private val SERVER_OWNED_EVENT_TYPES = listOf(
            CashDrawerEventType.OPEN.name,
            CashDrawerEventType.CASH_SALE.name,
        )

        /**
         * 🔴 **UN PAYLOAD SIN VENTAS NO AUTORIZA A SOLTAR NINGUNA VENTA.** Espejo del
         * guard de iOS (`CashDrawerServerMerge.ventasLocalesQueElServidorYaCubre`, que
         * abre con `guard servidorConfirmaVentas else { return [] }`).
         *
         * Que el server no reporte ni una venta NO es prueba de que la mía no exista —
         * es el estado normal de una tienda que lleva rato sin red, donde lo único que
         * confirma es su propia apertura. Barrer ahí le desaparecía al cajero dinero
         * que sí está en el cajón: el MISMO cajón daba 500000 en la tablet y 530000 en
         * el iPad. En este dominio el fail-safe no puede ser desaparecer dinero (mismo
         * criterio que la config de impresoras, que no se pisa con un refresh fallido).
         *
         * El `OPEN` sí se sigue barriendo siempre: su duplicado no mueve un centavo
         * (`computeExpectedAmount` no lo suma), sólo pinta la apertura dos veces en el
         * detalle del corte, y dejar de limpiarlo convertiría este guard en una excusa
         * para no reconciliar nada.
         */
        private fun tiposABorrar(servidorConfirmaVentas: Boolean): List<String> =
            if (servidorConfirmaVentas) {
                SERVER_OWNED_EVENT_TYPES
            } else {
                listOf(CashDrawerEventType.OPEN.name)
            }
    }

    /**
     * 🔴 **DESDE CUÁNDO CUENTA ESTA CAJA, LEÍDO DEL PAYLOAD Y NO DE LA SESIÓN YA
     * PARSEADA. `0` = el server no lo dijo, o sea SIN COTA.**
     *
     * Espejo de iOS (`CashDrawerRepository.ventanaDeLaCaja(delPayload:)`, commit
     * `ca4aa65`), que lo resolvió bien desde el principio y aquí seguía abierto.
     *
     * [parseSessionFromApi] rellena `openedAt` con `now` cuando el campo falta, para que
     * la pantalla tenga algo que pintar y para que `getOpenSession` pueda ordenar. Ese
     * `now` sirve para PINTAR; como cota de la protección del cajón sería catastrófico:
     * una ventana "de ahora en adelante" deja fuera a TODOS los cobros pendientes —todos
     * se encolaron antes de "ahora"—, la protección se colapsa entera y cada venta
     * cobrada sin red desaparece del arqueo de golpe.
     *
     * Entre las dos degradaciones se elige la de siempre: **primero no desaparecer
     * dinero de la pantalla del cajero.** Sin cota se vuelve al comportamiento anterior
     * a la ventana, que como mucho deja vivo un cobro atorado de ayer; con la cota
     * inventada se pierde TODO lo cobrado sin red. Es el mismo criterio con el que
     * `PrintConfigRepository` conserva una config vieja antes que quedarse sin imprimir:
     * un campo que falta puede quitar una cota, nunca hacer desaparecer dinero.
     *
     * Hoy es latente —el server siempre manda `openedAt`
     * (`cash-drawer.mobile.service.ts`)— pero la degradación iba en la dirección
     * prohibida, así que se cierra igual.
     *
     * 🔴 Por eso el arreglo NO es tocar [parseTimestamp]: sus otros tres llamadores
     * necesitan el `now`. Un `openedAt` en 0 pondría la sesión en 1970 y rompería el
     * orden de `getOpenSession` y la ventana del corte; un evento en 0 se caería de
     * toda ventana. La decisión se resuelve AQUÍ, en el sitio de la ventana, que es el
     * único que quiere "sin cota".
     */
    internal fun ventanaDeLaCaja(sessionObj: JsonObject): Long =
        parseTimestampOrNull((sessionObj["openedAt"] ?: sessionObj["createdAt"])?.jsonPrimitive?.contentOrNull) ?: 0L

    /**
     * `null` = no se pudo leer (campo ausente, `null` explícito, o texto que no es una
     * fecha). Con qué rellenar NO es la misma respuesta en todos lados, así que la
     * decide quien llama: [parseTimestamp] pone `now` para pintar, [ventanaDeLaCaja]
     * pone `0` para no acotar.
     */
    private fun parseTimestampOrNull(value: String?): Long? {
        if (value == null) return null
        // Server sends full ISO-8601 with millis + Z ("2026-07-17T19:50:18.274Z").
        return try {
            java.time.Instant.parse(value).toEpochMilli()
        } catch (_: Exception) {
            try {
                java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                }.parse(value)?.time
            } catch (_: Exception) {
                value.toLongOrNull()
            }
        }
    }

    /**
     * La fecha del server para PINTAR: si no se pudo leer, `now`. Lo usan la sesión y el
     * evento, donde un 0 sería una fecha de 1970 en pantalla y un orden roto.
     */
    private fun parseTimestamp(value: String?): Long =
        parseTimestampOrNull(value) ?: System.currentTimeMillis()
}
