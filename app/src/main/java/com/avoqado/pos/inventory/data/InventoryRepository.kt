package com.avoqado.pos.inventory.data

import android.util.Log
import com.avoqado.pos.BuildConfig
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.RespuestaProhibida
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.data.network.SesionCambiada
import com.avoqado.pos.core.data.network.conSello
import com.avoqado.pos.core.data.network.nuncaSalio
import com.avoqado.pos.inventory.data.local.InventoryTransferDao
import com.avoqado.pos.inventory.data.local.InventoryTransferEntity
import com.avoqado.pos.inventory.data.local.PurchaseOrderDao
import com.avoqado.pos.inventory.data.local.PurchaseOrderEntity
import com.avoqado.pos.inventory.data.model.InventoryTransfer
import com.avoqado.pos.inventory.data.model.PurchaseOrder
import com.avoqado.pos.inventory.data.model.PurchaseOrderItem
import com.avoqado.pos.inventory.data.model.PurchaseOrdersResponse
import com.avoqado.pos.inventory.data.model.CreateStockCountResponse
import com.avoqado.pos.inventory.data.model.StockCount
import com.avoqado.pos.inventory.data.model.StockCountItem
import com.avoqado.pos.inventory.data.model.StockCountType
import com.avoqado.pos.inventory.data.model.StockCountsResponse
import com.avoqado.pos.inventory.data.model.StockItem
import com.avoqado.pos.inventory.data.model.StockOverviewResponse
import com.avoqado.pos.inventory.data.model.Supplier
import com.avoqado.pos.inventory.data.model.SuppliersResponse
import com.avoqado.pos.inventory.data.model.TransferItem
import com.avoqado.pos.inventory.data.model.TransfersResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

// MARK: - API Request Models

/** hz:99a60f18:D1: el costo que la hoja «Crear orden» le pone a cada renglón (`GET …/purchase-orders/costos-sugeridos`). */
@Serializable
data class CostoSugerido(
    val id: String,
    val tipo: String,
    val nombre: String,
    val unidad: String? = null,
    /** Pesos por unidad del artículo; null = la persona lo escribe. */
    val costo: Double? = null,
    val fuente: String? = null,
    val ivaCompra: String,
    val comprable: Boolean,
    val motivo: String? = null,
)

@Serializable
private data class CostosSugeridosResponse(val data: List<CostoSugerido> = emptyList())

/** Un renglón del alta con llave: insumo O producto, cantidad entera, costo en pesos y su IVA de compra. */
@Serializable
data class RenglonNuevo(
    val productId: String? = null,
    val rawMaterialId: String? = null,
    val quantity: Int,
    val unitCost: Double,
    val unit: String,
    val ivaCompra: String,
)

/** El alta con llave (hz:99a60f18:D1). El ViewModel lo arma UNA vez; «Reintentar» manda el mismo texto. */
@Serializable
data class NuevaOrdenDeCompra(
    val operationId: String,
    val supplierId: String,
    val orderDate: String,
    val expectedDeliveryDate: String? = null,
    val notes: String? = null,
    val items: List<RenglonNuevo>,
)

/** Cómo terminó el alta. Sólo [Creada] dice que la orden existe; [EnDuda] pudo haber entrado (reintentar con el mismo texto). */
/** hz:99a60f18:D1: cómo terminó «Mandar por correo». `reintentar`: con la misma llave es seguro (no le llega dos veces). */
sealed interface DesenlaceDelCorreo {
    data class Enviado(val correo: String) : DesenlaceDelCorreo
    /**
     * [enDuda]: el correo pudo haber salido (la ventana dice «no se confirmó», no «no se mandó»). [deLaLlave]: el SERVIDOR contestó por
     * la LLAVE, o sea por todos sus intentos (Codex r14 #4); si no, el «no» es sólo de este toque (sin permiso, la orden cambió).
     */
    data class NoSalio(
        val mensaje: String,
        val reintentar: Boolean,
        val ordenCambio: Boolean = false,
        val enDuda: Boolean = reintentar,
        val deLaLlave: Boolean = false,
    ) : DesenlaceDelCorreo
}

internal const val SIN_CONEXION_CORREO = "Sin conexión. Toca «Reintentar» cuando vuelva la red: si el correo ya salió, no se le manda otro."
internal const val EN_DUDA_CORREO = "No sabemos si el correo salió. Toca «Reintentar»: si ya le llegó, no se le manda otro."
/** Codex r11 #6: el SERVIDOR no contestó a tiempo (15 s). La petición pudo llegar: no es «sin conexión». */
internal const val SIN_RESPUESTA_CORREO = "El servidor no contestó. Toca «Reintentar»: si el correo ya salió, no se le manda otro."

sealed interface DesenlaceDeAlta {
    data class Creada(val orden: PurchaseOrder) : DesenlaceDeAlta
    /** La petición no salió del aparato (sin red, o entró otra persona): no se creó nada. */
    data object NoSalio : DesenlaceDeAlta
    /** Salió y no hubo respuesta que leer: pudo crearse. */
    data object EnDuda : DesenlaceDeAlta
    /** El SERVIDOR la rechazó y dijo por qué: no se creó nada. */
    data class Rechazada(val mensaje: String) : DesenlaceDeAlta
}

@Serializable
private data class UpdateStatusRequest(
    val status: String,
)

/** «Enviar orden» con la versión que vio la persona y el SERVIDOR contestó que la orden cambió (409, Codex r9 #2): hay que releerla. */
class OrdenCambiada(message: String) : Exception(message)

/** El estado que la tablet VIO: si otra ya la cambió, el SERVIDOR no guarda y dice cómo quedó (hz:a96be2f0:D2). */
@Serializable
private data class CambioDeTransferencia(
    val status: String,
    val fromStatus: String,
)

@Serializable
data class ReceiveItemRequest(
    val purchaseOrderItemId: String,
    val receivedQuantity: Int,
    /**
     * Los «Ya recibidos» que enseñaba el renglón al abrir la hoja (hz:b269897f:D1). El SERVIDOR lo compara con la orden
     * bloqueada: si otra entrega movió el renglón contesta 409 `RECEIVE_ORDER_CHANGED` sin escribir. `null` = como antes.
     */
    val quantityReceivedBefore: Int? = null,
)

/**
 * El SERVIDOR ya resolvió la recepción (409 «La orden cambió») o no se supo si entró: la orden abierta quedó vieja. Con `releida`, la
 * ficha enseña la orden al día y el mensaje dice qué pasó; sin ella, la pantalla sale a la lista (hz:b269897f:D1, Codex r15 #2).
 */
class RecepcionYaResuelta(message: String, val releida: Boolean) : Exception(message)

/** Tras «La orden cambió» la captura se descarta: la pantalla vuelve a la lista con este aviso (hz:b269897f:D1). */
const val LA_ORDEN_CAMBIO =
    "Alguien más cambió esta orden mientras capturabas: se borró tu captura. Así quedó la orden: captura lo que llegó."

/** Si tras el 409 la lista no se pudo recargar, abrir la orden enseñaría lo de antes: el aviso lo dice (Codex r7 #5). */
const val NO_SE_PUDO_RECARGAR =
    "No se pudo cargar cómo quedó: cuando vuelva la conexión, desliza la lista hacia abajo para actualizarla y vuelve a abrirla."

const val LA_ORDEN_CAMBIO_SIN_RECARGA =
    "Alguien más cambió esta orden mientras capturabas: se borró tu captura. " + NO_SE_PUDO_RECARGAR

/**
 * La respuesta se perdió (sin red, tiempo agotado, 5xx, 408, 429 o una página que no es del SERVIDOR): la tablet no guarda el envío
 * ni lo repite. Relee la orden y la enseña como quedó (hz:b269897f:D1, camino D, founder 8-dic). Volver a capturar no suma dos veces:
 * cada renglón lleva los «Ya recibidos» que vio quien capturó y, si el envío perdido sí entró (o entra después), el SERVIDOR contesta
 * «La orden cambió» sin escribir.
 */
const val NO_SUPIMOS_SI_SE_GUARDO =
    "No supimos si se guardó la recepción. Así quedó la orden: revisa «Ya recibidos»; si no aparece lo que capturaste, vuelve a " +
        "capturarlo (no se suma dos veces)."

const val NO_SUPIMOS_SIN_RECARGA =
    "No supimos si se guardó la recepción. " + NO_SE_PUDO_RECARGAR + " Si no aparece lo que capturaste, vuelve a capturarlo (no se suma dos veces)."

@Serializable
private data class ReceivePORequest(
    val items: List<ReceiveItemRequest>,
    /** «Sí, llegaron otras» tras el 409 `RECEIVE_LOOKS_REPEATED` (hz:b269897f:D1). `null` se omite. */
    val confirmarRepetida: Boolean? = null,
)

/**
 * El SERVIDOR vio esa MISMA cantidad recibida hace minutos en el renglón y pregunta «¿Son otras?» (409 `RECEIVE_LOOKS_REPEATED`,
 * hz:b269897f:D1, founder 8-dic «A»). No entró nada: la hoja sigue con lo capturado y ENCARGADO elige.
 */
class RecepcionRepetida(message: String) : Exception(message)

/**
 * «Hace 3 min ya se registraron 2 de Harina, por Ana López.», un renglón por línea y TODOS: con «Volver», ENCARGADO pone en 0 los que
 * eran los mismos, y no puede quitar un renglón que la ventana no nombró (Codex r22 #1). El texto de la ventana se desplaza.
 */
internal fun textoDeRepetida(delServidor: org.json.JSONObject, ahoraMs: Long = System.currentTimeMillis()): String {
    val lista = delServidor.optJSONObject("details")?.optJSONArray("repetidos") ?: delServidor.optJSONArray("repetidos")
    val lineas = (0 until (lista?.length() ?: 0)).mapNotNull { i ->
        val r = lista!!.optJSONObject(i) ?: return@mapNotNull null
        val cuando = runCatching { java.time.Instant.parse(r.optString("recibidoEn")).toEpochMilli() }.getOrNull()
        val minutos = cuando?.let { ((ahoraMs - it) / 60_000).coerceAtLeast(1) }
        val cantidad = r.optDouble("cantidad").let { if (it % 1.0 == 0.0) it.toLong().toString() else it.toString() }
        val por = r.optString("por").takeIf { it.isNotBlank() && it != "null" }
        // Con su unidad si la trae («4 kg de Harina», «2 caja de Vasos»; traslados y compras la mandan), con las mismas etiquetas
        // que la captura (Codex r3 #4 y r4 #5). Sin unidad, sólo la cantidad.
        val unidad = r.optString("unidad").takeIf { it.isNotBlank() && it != "null" }
            ?.let { " " + com.avoqado.pos.inventory.waste.domain.etiquetaDeUnidad(it) }.orEmpty()
        buildString {
            append(if (minutos != null) "Hace $minutos min" else "Hace poco")
            append(if (cantidad == "1") " ya se registró 1$unidad de " else " ya se registraron $cantidad$unidad de ")
            append(r.optString("nombre", "este artículo"))
            if (por != null) append(", por $por")
            append(".")
        }
    }
    return lineas.joinToString("\n").ifBlank { delServidor.optString("message", "Hace poco ya se recibió esa misma cantidad.") }
}

@Serializable
data class CreateTransferRequest(
    val fromLocationName: String,
    val toLocationName: String,
    val items: List<CreateTransferItemRequest>,
    val notes: String? = null,
)

/** Lo que ve quien opera cuando una transferencia no se confirma (hz:8a5afd58:D5). */
const val TRANSFERENCIA_SIN_CONEXION = "Sin conexión: las transferencias necesitan internet."
const val TRANSFERENCIA_SIN_CONFIRMAR = "No supimos si se guardó: revisa la lista antes de repetirlo."

/** El «no» de permisos ya salió en el aviso de la app (o la persona canceló el PIN de gerente): Inventario no pone otro. */
class RechazoYaAvisado : Exception()

@Serializable
data class CreateTransferItemRequest(
    val productId: String,
    val productName: String,
    val quantity: Int,
    val unit: String? = null,
)

// MARK: - Conteo de inventario: cuerpo y respuesta cruda

/**
 * Una línea del PUT del conteo. `contadoHaceMs` (D10, `hz:ddfcd1d0:D10`): hace cuánto se contó la línea, medido con el
 * reloj de ESTE aparato al mandar. Es una duración, no una hora: un reloj desfasado no la mueve. Con ella el SERVIDOR
 * sabe desde cuándo cuenta la línea y deja encima lo que se vendió después (antes, confirmar «regresaba» lo vendido
 * entre contar y confirmar). Nula = no se sabe (se omite: `encodeDefaults = false`) y el servidor usa su regla de siempre.
 */
@Serializable
data class LineaContadaRequest(val id: String, val counted: Double, val contadoHaceMs: Long? = null)

/** Hace cuánto se contó una línea (`countedAt` en ISO, del reloj de este aparato). Nulo si no hay hora legible. */
internal fun contadoHaceMs(countedAt: String?, ahora: java.time.Instant = java.time.Instant.now()): Long? {
    if (countedAt.isNullOrBlank()) return null
    val contado = runCatching { java.time.Instant.parse(countedAt) }.getOrNull() ?: return null
    return java.time.Duration.between(contado, ahora).toMillis().coerceAtLeast(0L)
}

/**
 * Cuerpo del PUT del conteo. Con `encodeDefaults = false`, una `note` nula se OMITE —
 * que es justo lo que el servidor espera: allí `note !== undefined` sobreescribe, así que
 * mandar `"note": null` en un envío incremental borraría la nota que el cajero ya escribió.
 */
@Serializable
data class ActualizarConteoRequest(
    val items: List<LineaContadaRequest>,
    val note: String? = null,
    val expectedRevision: Int? = null,
    // hz:fadcb147:D35 — el número del envío del aparato; nulos, no viajan (apps viejas y envíos sin número).
    val writeId: String? = null,
    val writeSeq: Int? = null,
)

@Serializable
private data class EscrituraConRevisionRequest(
    val expectedRevision: Int? = null,
    val writeId: String? = null,
    val writeSeq: Int? = null,
)

/**
 * Respuesta cruda de un escritor: código HTTP y cuerpo. La clasificación vive en `ConteoEnCurso`.
 *
 * Dos códigos sintéticos, y distinguirlos es lo que hace que el aviso de la pantalla sea CIERTO:
 * - `0` = **no hubo transporte** (sin red). La pantalla puede decir «Sin conexión» sin mentir.
 * - `-1` ([SIN_VENUE]) = **no hay venue activo**. Reusar el `0` aquí pintaría la banda de offline
 *   con la red perfecta, y el cajero decide con ese aviso (`.claude/rules/todo-funciona-sin-red.md`).
 *
 * Los dos caen en REINTENTAR (`ConteoEnCurso.clasificarEnvio`), que es el lado seguro: lo contado
 * se queda en el borrador del aparato en vez de darse por rechazado.
 */
data class RespuestaHttp(val code: Int, val body: String) {
    private val metadatos: MetadatosDeRespuesta by lazy(LazyThreadSafetyMode.NONE) {
        runCatching {
            val raiz = Json.parseToJsonElement(body).jsonObject
            val detalles = raiz["details"]?.jsonObject
            val revision = raiz["revision"]?.jsonPrimitive?.intOrNull
                ?: raiz["count"]?.jsonObject?.get("revision")?.jsonPrimitive?.intOrNull
            val codigo = raiz["code"]?.jsonPrimitive?.contentOrNull
            val conflicto = if (codigo == ConteoEnCurso.CODIGO_CONFLICTO_REVISION && detalles != null) {
                ConflictoRevision(
                    code = codigo,
                    message = raiz["message"]?.jsonPrimitive?.contentOrNull
                        ?: ConteoEnCurso.CONFLICTO_REVISION,
                    venueId = detalles["venueId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    countId = detalles["countId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    expectedRevision = detalles["expectedRevision"]?.jsonPrimitive?.intOrNull,
                    currentRevision = detalles["currentRevision"]?.jsonPrimitive?.intOrNull,
                    status = detalles["status"]?.jsonPrimitive?.contentOrNull,
                )
            } else {
                null
            }
            MetadatosDeRespuesta(revision, codigo, conflicto, raiz["message"]?.jsonPrimitive?.contentOrNull)
        }.getOrDefault(MetadatosDeRespuesta())
    }

    /** Revisión devuelta por un escritor, tanto en la raíz como dentro de `count`. */
    val revision: Int? get() = metadatos.revision

    /** Código estable del servidor. El cuerpo crudo sigue disponible para contratos anteriores. */
    val codigo: String? get() = metadatos.codigo

    /** Detalle estructurado del 409 de revisión; null para cualquier otro error. */
    val conflictoRevision: ConflictoRevision? get() = metadatos.conflictoRevision

    /** El `message` del cuerpo: lo que se le enseña a la persona en vez del JSON crudo (hz:7dc9092c:D9). */
    val mensaje: String? get() = metadatos.mensaje

    /**
     * Las líneas que el confirm NO aplicó por Shopify (C12). Vacía si el campo no vino — y no viene en un servidor
     * viejo, cuando todo se aplicó, ni en el reintento `alreadyCompleted`: por eso quien cierra el conteo relee el
     * GET (`shopifyHeld`) antes de concluir que todo se aplicó.
     */
    val noAplicados: List<NoAplicadoDelConfirm> by lazy(LazyThreadSafetyMode.NONE) {
        ConteoNoAplicado.decodificarNoAplicados(body)
    }
}

private data class MetadatosDeRespuesta(
    val revision: Int? = null,
    val codigo: String? = null,
    val conflictoRevision: ConflictoRevision? = null,
    val mensaje: String? = null,
)

/** No hay venue activo. NO es «sin red» (ése es el `0`) — ver [RespuestaHttp]. */
const val SIN_VENUE = -1

/** Lo más que acepta el servidor por página de `stock-overview` (`inventory.mobile.controller.ts`). Pedir más no sirve. */
private const val PAGINA_DE_EXISTENCIAS = 100

@Singleton
class InventoryRepository @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
    private val purchaseOrderDao: PurchaseOrderDao,
    private val inventoryTransferDao: InventoryTransferDao,
) : InventoryCountTransport {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    private val _stockItems = MutableStateFlow<List<StockItem>>(emptyList())
    val stockItems: StateFlow<List<StockItem>> = _stockItems.asStateFlow()

    private val _stockCounts = MutableStateFlow<List<StockCount>>(emptyList())
    val stockCounts: StateFlow<List<StockCount>> = _stockCounts.asStateFlow()

    private val _purchaseOrders = MutableStateFlow<List<PurchaseOrder>>(emptyList())
    val purchaseOrders: StateFlow<List<PurchaseOrder>> = _purchaseOrders.asStateFlow()

    /** La última carga de órdenes de compra falló: la lista que se ve es la guardada (o nada), no «Sin órdenes» (hz:8a5afd58:D2). */
    private val _purchaseOrdersLoadFailed = MutableStateFlow(false)
    val purchaseOrdersLoadFailed: StateFlow<Boolean> = _purchaseOrdersLoadFailed.asStateFlow()

    /** Número de la última carga de órdenes: sólo ella escribe el aviso (dos cargas que se cruzan, Codex D2 r2). */
    private val cargaDeOrdenes = java.util.concurrent.atomic.AtomicLong()

    private val _transfers = MutableStateFlow<List<InventoryTransfer>>(emptyList())
    val transfers: StateFlow<List<InventoryTransfer>> = _transfers.asStateFlow()

    private val _suppliers = MutableStateFlow<List<Supplier>>(emptyList())
    val suppliers: StateFlow<List<Supplier>> = _suppliers.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    /**
     * hz:fadcb147:D27/D28 — la última lectura de la lista vigente falló por falta de red. Con la lista vacía, la pantalla
     * dice «Sin conexión…» en vez de «No hay…» (que invitaba a crear un conteo que ya existía). La apaga la siguiente
     * respuesta del servidor, buena o mala. No se guarda nada en disco (decisión del founder).
     */
    private val _existenciasSinRed = MutableStateFlow(false)
    val existenciasSinRed: StateFlow<Boolean> = _existenciasSinRed.asStateFlow()
    private val _conteosSinRed = MutableStateFlow(false)
    val conteosSinRed: StateFlow<Boolean> = _conteosSinRed.asStateFlow()
    /** Los insumos se leen aparte y pueden fallar solos (Codex r1 #5). */
    private val _insumosSinRed = MutableStateFlow(false)
    val insumosSinRed: StateFlow<Boolean> = _insumosSinRed.asStateFlow()
    /** La lista de conteos está vacía y su lectura va en camino: no se invita a crear uno que quizá ya existe (Codex r1 #4). */
    private val _conteosCargando = MutableStateFlow(false)
    val conteosCargando: StateFlow<Boolean> = _conteosCargando.asStateFlow()

    fun clearCache() {
        // Lo que venga en camino es de la sucursal que se deja: no se aplica al llegar.
        generacionDeSucursal.incrementAndGet()
        _stockItems.value = emptyList()
        // Los insumos también: se quedaban los de la sucursal anterior y «Agregar artículos» los ofrecía (Codex r1, D7).
        _countableRawMaterials.value = emptyList()
        rawMaterialIdSet = emptySet()
        _stockCounts.value = emptyList()
        _purchaseOrders.value = emptyList()
        _purchaseOrdersLoadFailed.value = false
        _transfers.value = emptyList()
        _suppliers.value = emptyList()
        _isLoading.value = false
        _existenciasSinRed.value = false
        _conteosSinRed.value = false
        _insumosSinRed.value = false
        _conteosCargando.value = false
    }

    /** El venue activo. La pantalla del conteo llavea con esto su borrador en disco. */
    fun venueIdActual(): String? = secureStorage.venueId

    /** hz:99a60f18:D1: el sello de la sesión y quién la tiene, para que el alta de una persona no salga ni pinte con la de otra. */
    fun selloDeSesion(): Long = secureStorage.generacion

    fun personaEnSesion(): String? = secureStorage.userId

    /**
     * El NOMBRE del venue activo, para nombrar la sucursal en un aviso. Un `venueId` es un cuid:
     * enseñárselo al cajero no le dice a dónde volver.
     */
    fun venueNameActual(): String? = secureStorage.venueDisplayName

    /**
     * Marca una petición como «corre sola»: su 403 no saca el modal global de permisos ni abre el
     * teclado del PIN de gerente encima de la pantalla en la que esté el cajero
     * (`ForbiddenInterceptor:94`). Misma convención que `ArticlesRepository.markBackground`.
     */
    private fun Request.Builder.marcarDeFondo(deFondo: Boolean): Request.Builder = apply {
        if (deFondo) header(ForbiddenInterceptor.BACKGROUND_HEADER, "1")
    }

    private fun venueBaseUrl(): String? = secureStorage.venueId?.let(::venueBaseUrl)

    private fun venueBaseUrl(venueId: String): String? {
        if (venueId.isBlank()) return null
        // Sólo los tests de JVM ponen esta propiedad (MockWebServer); en el aparato no existe.
        // 🔴 El candado de DEBUG no es ceremonia: este cliente lleva `AuthInterceptor`, que estampa
        // el `Bearer` decidiendo por RUTA y no por host, así que en release cualquier código del
        // proceso que pusiera la propiedad mandaría el token de inventario a otro servidor, mudo.
        val base = (if (BuildConfig.DEBUG) System.getProperty("avoqado.test.baseUrl") else null)
            ?: ApiConstants.BASE_URL
        return "$base/mobile/venues/$venueId"
    }

    // MARK: - Stock Overview

    /**
     * 🔴 Codex r10: las existencias y los insumos se piden por más de un camino (refrescos, la recuperación al abrir un
     * conteo), y una respuesta VIEJA que llegaba tarde pisaba la más reciente: tras una merma se veía 94 y la vieja la
     * regresaba a 96. Una respuesta se aplica sólo si es MÁS NUEVA que la última ya aplicada de su lista: la vieja que
     * llega tarde se descarta. Y una consulta más nueva que FALLA no tira la respuesta buena de la anterior (hz:a66e7173,
     * Codex r2: con «gana la última pedida», ese fallo dejaba la lista sin el conteo recién confirmado). Una consulta
     * superada que falla sigue sin contar como fallo. La lista «Conteos» usa la misma regla (D6). iOS aún usa «gana la
     * última pedida».
     */
    private val ultimaConsultaDeExistencias = java.util.concurrent.atomic.AtomicLong(0)
    private val ultimaConsultaDeInsumos = java.util.concurrent.atomic.AtomicLong(0)
    private val ultimaConsultaDeConteos = java.util.concurrent.atomic.AtomicLong(0)
    private val aplicadaDeExistencias = java.util.concurrent.atomic.AtomicLong(0)
    private val aplicadaDeInsumos = java.util.concurrent.atomic.AtomicLong(0)
    private val aplicadaDeConteos = java.util.concurrent.atomic.AtomicLong(0)

    /** Sube al cambiar de sucursal: lo que venía en camino es de la que se deja y no se aplica al llegar. */
    private val generacionDeSucursal = java.util.concurrent.atomic.AtomicLong(0)

    /** ¿Esta consulta es más nueva que la última aplicada? Si sí, queda anotada como la aplicada. */
    private fun java.util.concurrent.atomic.AtomicLong.avanzaA(consulta: Long): Boolean {
        while (true) {
            val aplicada = get()
            if (consulta <= aplicada) return false
            if (compareAndSet(aplicada, consulta)) return true
        }
    }
    suspend fun fetchStockOverview(): Result<Unit> {
        val base = venueBaseUrl() ?: return Result.failure(IllegalStateException("Sin venue activo"))
        val estaConsulta = ultimaConsultaDeExistencias.incrementAndGet()
        val sucursal = generacionDeSucursal.get()
        // Refresh de fondo silencioso: sin skeleton encima de datos buenos (spec refresco §6).
        _isLoading.value = _stockItems.value.isEmpty()

        return try {
            // hz:7dc9092c:D8: el servidor pagina (50 por defecto, tope 100) y aquí sólo se pedía la primera página: con más
            // de 50 productos, la lista, el buscador y «Agregar artículos» del cíclico no veían el resto. Se recorren TODAS
            // y la lista se publica completa y de una vez: media lista haría creer que lo demás ya no existe. Un renglón
            // repetido entre páginas (empate de nombre en un servidor sin desempate) cuenta una sola vez.
            // ponytail: páginas en serie de 100; con miles de productos son decenas de peticiones por recarga. Si pesa:
            // una página más grande medida en el servidor, o bajar sólo lo cambiado desde la última carga.
            val todos = LinkedHashMap<String, StockItem>()
            var pagina = 1
            var totalDeLaPrimera: Int? = null
            var yaSeRepitio = false
            while (true) {
                val request = Request.Builder()
                    .url("$base/inventory/stock-overview?page=$pagina&pageSize=$PAGINA_DE_EXISTENCIAS")
                    .build()

                val (responseCode, body) = withContext(Dispatchers.IO) {
                    val response = client.newCall(request).execute()
                    response.code to (response.body?.string() ?: "")
                }
                if (sucursal != generacionDeSucursal.get()) return Result.success(Unit)
                if (responseCode !in 200..299 || body.isEmpty()) {
                    if (estaConsulta != ultimaConsultaDeExistencias.get()) return Result.success(Unit)
                    _existenciasSinRed.value = false // contestó el servidor: no es falta de red
                    // Fallo tipado, datos previos INTACTOS (spec refresco §4.1), también si falla una página intermedia.
                    Log.e("📦", "❌ Stock overview fetch failed: HTTP $responseCode (página $pagina)")
                    return Result.failure(Exception("Stock overview HTTP $responseCode"))
                }
                val result = json.decodeFromString<StockOverviewResponse>(body)
                val paginacion = result.pagination
                // Codex r1 #1: si el total cambió entre páginas, alguien dio de alta o archivó a media descarga y las
                // páginas se corrieron (sobraría uno archivado y faltaría uno activo): se empieza otra vez, una sola.
                // Un renombre no cambia el total y puede saltar uno hasta la siguiente recarga (declarado).
                val cambioElTotal = paginacion != null && totalDeLaPrimera != null && paginacion.total != totalDeLaPrimera
                if (cambioElTotal && !yaSeRepitio) {
                    yaSeRepitio = true
                    todos.clear()
                    totalDeLaPrimera = null
                    pagina = 1
                    continue
                }
                if (totalDeLaPrimera == null) totalDeLaPrimera = paginacion?.total
                result.items.forEach { todos.putIfAbsent(it.id, it) }
                if (paginacion == null || result.items.isEmpty() || paginacion.pageSize <= 0 ||
                    pagina * paginacion.pageSize >= paginacion.total
                ) break
                // Codex r1 #4: si ya salió una descarga más nueva, ésta deja de pedir páginas; la nueva publica.
                if (estaConsulta != ultimaConsultaDeExistencias.get()) return Result.success(Unit)
                pagina++
            }
            if (!aplicadaDeExistencias.avanzaA(estaConsulta)) return Result.success(Unit) // ya se aplicó una más nueva
            _stockItems.value = todos.values.toList()
            _existenciasSinRed.value = false
            Log.d("📦", "✅ Loaded ${todos.size} stock items ($pagina páginas)")
            Result.success(Unit)
        } catch (e: Exception) {
            if (estaConsulta != ultimaConsultaDeExistencias.get() || sucursal != generacionDeSucursal.get()) return Result.success(Unit)
            _existenciasSinRed.value = ServerErrorText.isOffline(e)
            Log.e("📦", "❌ Stock overview fetch error: ${e.message}")
            Result.failure(e)
        } finally {
            // Sólo la consulta vigente apaga el cargador: una superada no lo quita mientras la nueva sigue en camino.
            if (estaConsulta == ultimaConsultaDeExistencias.get()) _isLoading.value = false
        }
    }

    // Ingredients (raw materials) in StockItem shape so the cycle-count picker
    // and barcode matching reuse the product UI unchanged. Kept SEPARATE from
    // stockItems: the general stock overview must not change.
    private val _countableRawMaterials = MutableStateFlow<List<StockItem>>(emptyList())
    val countableRawMaterials: StateFlow<List<StockItem>> = _countableRawMaterials.asStateFlow()
    private var rawMaterialIdSet: Set<String> = emptySet()

    fun isRawMaterial(id: String): Boolean = rawMaterialIdSet.contains(id)

    @kotlinx.serialization.Serializable
    private data class RawMaterialLite(
        val id: String,
        val name: String = "",
        val sku: String? = null,
        val gtin: String? = null,
        val unit: String? = null,
        val onHand: Double = 0.0,
    )

    @kotlinx.serialization.Serializable
    private data class RawMaterialsResponse(val success: Boolean = false, val rawMaterials: List<RawMaterialLite> = emptyList())

    suspend fun fetchRawMaterials(): Result<Unit> {
        val base = venueBaseUrl() ?: return Result.failure(IllegalStateException("Sin venue activo"))
        val estaConsulta = ultimaConsultaDeInsumos.incrementAndGet()
        val sucursal = generacionDeSucursal.get()
        return try {
            val request = Request.Builder().url("$base/inventory/raw-materials").build()
            val (code, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }
            if (sucursal != generacionDeSucursal.get()) return Result.success(Unit)
            if (code in 200..299 && body.isNotEmpty()) {
                val result = json.decodeFromString<RawMaterialsResponse>(body)
                if (!aplicadaDeInsumos.avanzaA(estaConsulta)) return Result.success(Unit) // ya se aplicó una más nueva
                _countableRawMaterials.value = result.rawMaterials.map {
                    StockItem(
                        id = it.id, name = it.name, sku = it.sku, gtin = it.gtin,
                        imageUrl = null, onHand = it.onHand, available = it.onHand,
                        onOrder = 0.0, categoryName = "Insumo", unit = it.unit,
                    )
                }
                rawMaterialIdSet = result.rawMaterials.map { it.id }.toSet()
                _insumosSinRed.value = false
                Log.d("📦", "✅ Loaded ${rawMaterialIdSet.size} raw materials")
                Result.success(Unit)
            } else {
                if (estaConsulta != ultimaConsultaDeInsumos.get()) return Result.success(Unit)
                _insumosSinRed.value = false
                Log.e("📦", "❌ Raw materials fetch failed: HTTP $code")
                Result.failure(Exception("Raw materials HTTP $code"))
            }
        } catch (e: Exception) {
            if (estaConsulta != ultimaConsultaDeInsumos.get() || sucursal != generacionDeSucursal.get()) return Result.success(Unit)
            _insumosSinRed.value = ServerErrorText.isOffline(e)
            Log.e("📦", "❌ Raw materials fetch error: ${e.message}")
            Result.failure(e)
        }
    }

    // MARK: - Stock Counts

    suspend fun fetchStockCounts(): Result<Unit> {
        val base = venueBaseUrl() ?: return Result.failure(IllegalStateException("Sin venue activo"))
        val estaConsulta = ultimaConsultaDeConteos.incrementAndGet()
        val sucursal = generacionDeSucursal.get()
        _conteosCargando.value = _stockCounts.value.isEmpty()

        return try {
            val request = Request.Builder()
                .url("$base/inventory/stock-counts")
                .build()

            val (responseCode, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }
            if (sucursal != generacionDeSucursal.get()) {
                // Quien la pidió lee la lista en cuanto regresa: con la sucursal cambiada no hay nada que comprobar en ella.
                Result.failure(IllegalStateException("Cambió la sucursal mientras se leían los conteos"))
            } else if (responseCode in 200..299 && body.isNotEmpty()) {
                val result = json.decodeFromString<StockCountsResponse>(body)
                // Si ya se aplicó una más nueva, la lista que queda es al menos tan reciente como esta respuesta.
                if (aplicadaDeConteos.avanzaA(estaConsulta)) {
                    _stockCounts.value = result.counts
                    _conteosSinRed.value = false
                }
                Log.d("📦", "✅ Loaded ${result.counts.size} stock counts")
                Result.success(Unit)
            } else {
                Log.e("📦", "❌ Stock counts fetch failed: HTTP $responseCode")
                if (estaConsulta == ultimaConsultaDeConteos.get()) _conteosSinRed.value = false
                falloDeConteos(estaConsulta, sucursal, Exception("Stock counts HTTP $responseCode"))
            }
        } catch (e: Exception) {
            Log.e("📦", "❌ Stock counts fetch error: ${e.message}")
            if (estaConsulta == ultimaConsultaDeConteos.get() && sucursal == generacionDeSucursal.get()) {
                _conteosSinRed.value = ServerErrorText.isOffline(e)
            }
            falloDeConteos(estaConsulta, sucursal, e)
        } finally {
            if (estaConsulta == ultimaConsultaDeConteos.get()) _conteosCargando.value = false
        }
    }

    /**
     * Esta lectura falló. Si mientras tanto llegó una MÁS NUEVA de la misma sucursal, la lista que hay es posterior a lo que ésta
     * pedía y quien la pidió puede leerla: sin esto, tras confirmar salía «No se pudo comprobar…» con la respuesta a la vista.
     */
    private fun falloDeConteos(consulta: Long, sucursal: Long, causa: Exception): Result<Unit> =
        if (sucursal == generacionDeSucursal.get() && aplicadaDeConteos.get() > consulta) Result.success(Unit)
        else Result.failure(causa)

    // MARK: - Create Stock Count

    suspend fun createStockCount(type: StockCountType, productIds: List<String>? = null, rawMaterialIds: List<String>? = null): Result<StockCount> {
        val base = venueBaseUrl() ?: return Result.failure(Exception("No venue"))

        return try {
            val bodyJson = buildString {
                append("{\"type\":\"${type.name}\"")
                if (productIds != null && productIds.isNotEmpty()) {
                    append(",\"productIds\":[${productIds.joinToString(",") { "\"$it\"" }}]")
                }
                // Opt-in: FULL counts also list ingredients (raw materials).
                // Old servers ignore the flag.
                if (type == StockCountType.FULL) {
                    append(",\"includeRawMaterials\":true")
                }
                if (rawMaterialIds != null && rawMaterialIds.isNotEmpty()) {
                    append(",\"rawMaterialIds\":[${rawMaterialIds.joinToString(",") { "\"$it\"" }}]")
                }
                append("}")
            }

            val request = Request.Builder()
                .url("$base/inventory/stock-counts")
                .post(bodyJson.toRequestBody("application/json".toMediaType()))
                .build()

            val (code, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

            if (code in 200..299 && body.isNotEmpty()) {
                val result = json.decodeFromString<CreateStockCountResponse>(body)
                val count = result.count ?: return Result.failure(Exception("No count in response"))
                Log.d("📦", "✅ Stock count created: ${count.id} (${count.items.size} items)")
                Result.success(count)
            } else {
                Log.e("📦", "❌ Create stock count failed ($code): $body")
                Result.failure(Exception("Error al crear conteo ($code)"))
            }
        } catch (e: Exception) {
            Log.e("📦", "❌ Create stock count error: ${e.message}")
            Result.failure(e)
        }
    }

    // MARK: - Update Stock Count

    /**
     * El PUT del conteo, con el cuerpo SERIALIZADO (no concatenado). Antes se armaba a mano
     * escapando sólo las comillas: una nota con un salto de línea producía un JSON inválido y
     * el servidor contestaba 400 — el cajero perdía su avance sin motivo visible.
     */
    private suspend fun putStockCount(
        venueId: String,
        countId: String,
        items: List<StockCountItem>,
        note: String?,
        expectedRevision: Int?,
        deFondo: Boolean,
        envio: EnvioDeConteo? = null,
    ): RespuestaHttp {
        // `venueBaseUrl()` va DENTRO del try: lee de `EncryptedSharedPreferences` y puede lanzar
        // (Tink/keystore). La interfaz promete que estos escritores NUNCA lanzan, y quien llama
        // no tiene `catch`: una excepción aquí reventaría dentro del `viewModelScope`.
        return try {
            val base = venueBaseUrl(venueId) ?: return RespuestaHttp(SIN_VENUE, "No venue")
            val bodyJson = json.encodeToString(
                ActualizarConteoRequest(
                    // La edad se mide AQUÍ, al armar el envío: un avance que se reintenta más tarde lleva su edad de ese momento.
                    items = items.map { LineaContadaRequest(id = it.id, counted = it.counted, contadoHaceMs = contadoHaceMs(it.countedAt)) },
                    note = note,
                    expectedRevision = expectedRevision,
                    writeId = envio?.writeId,
                    writeSeq = envio?.seq,
                ),
            )
            val request = Request.Builder()
                .url("$base/inventory/stock-counts/$countId")
                .marcarDeFondo(deFondo)
                .put(bodyJson.toRequestBody("application/json".toMediaType()))
                .build()
            withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                RespuestaHttp(response.code, response.body?.string() ?: "")
            }
        } catch (e: Exception) {
            Log.e("📦", "❌ PUT stock count error: ${e.message}")
            RespuestaHttp(0, e.message ?: "")
        }
    }

    /**
     * El PUT FINAL (el del confirm), con el código TAL CUAL — quien llama lo clasifica con
     * `ConteoEnCurso.clasificarEnvio`, igual que el incremental.
     *
     * 🔴 Nace de que [updateStockCount] envolvía el 404 en un `Result.failure` genérico: al
     * confirmar un conteo que otro aparato ya cerró, la pantalla decía «No se pudo guardar el
     * conteo. Intenta de nuevo.» — y reintentar no podía funcionar NUNCA. El conflicto se conoce
     * aquí y se pierde una línea después.
     */
    override suspend fun enviarFinal(
        venueId: String,
        countId: String,
        items: List<StockCountItem>,
        note: String?,
        expectedRevision: Int,
    ): RespuestaHttp =
        // NO de fondo: lo dispara un toque del cajero, así que conserva el modal de permisos y el
        // teclado de gerente. Sólo el envío automático se marca de fondo.
        putStockCount(venueId, countId, items, note, expectedRevision, deFondo = false)

    override suspend fun enviarFinal(
        venueId: String,
        countId: String,
        items: List<StockCountItem>,
        note: String?,
        expectedRevision: Int,
        envio: EnvioDeConteo,
    ): RespuestaHttp = putStockCount(venueId, countId, items, note, expectedRevision, deFondo = false, envio = envio)

    suspend fun enviarFinal(countId: String, items: List<StockCountItem>, note: String?): RespuestaHttp {
        val venueId = secureStorage.venueId ?: return RespuestaHttp(SIN_VENUE, "No venue")
        return putStockCount(venueId, countId, items, note, expectedRevision = null, deFondo = false)
    }

    /**
     * Envoltura histórica de [enviarFinal] con forma de `Result`. Se conserva porque fija por
     * prueba dos contratos del PUT que nada más cubre (la nota escapada por el serializador y que
     * NO va marcado de fondo); el camino del confirm usa [enviarFinal], que sí conserva el código.
     */
    suspend fun updateStockCount(
        countId: String,
        items: List<StockCountItem>,
        note: String? = null,
    ): Result<Unit> {
        val r = enviarFinal(countId, items, note)
        return if (r.code in 200..299) {
            Log.d("📦", "✅ Stock count updated: $countId")
            Result.success(Unit)
        } else {
            Log.e("📦", "❌ Update stock count failed (${r.code}): ${r.body}")
            Result.failure(Exception("Error al actualizar conteo (${r.code})"))
        }
    }

    // MARK: - Confirm Stock Count

    /**
     * POST …/confirm con el código TAL CUAL, hermano de [enviarFinal]. Mismo motivo: un 404 aquí
     * significa «este conteo ya no está en progreso», no «vuelve a intentarlo».
     */
    override suspend fun confirmarConteo(
        venueId: String,
        countId: String,
        expectedRevision: Int,
    ): RespuestaHttp {
        // `venueBaseUrl()` va DENTRO del try por lo mismo que en `putStockCount`: lee de
        // `EncryptedSharedPreferences` y puede lanzar.
        return try {
            val base = venueBaseUrl(venueId) ?: return RespuestaHttp(SIN_VENUE, "No venue")
            val body = json.encodeToString(EscrituraConRevisionRequest(expectedRevision))
            val request = Request.Builder()
                .url("$base/inventory/stock-counts/$countId/confirm")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                RespuestaHttp(response.code, response.body?.string() ?: "")
            }
        } catch (e: Exception) {
            Log.e("📦", "❌ Confirm stock count error: ${e.message}")
            RespuestaHttp(0, e.message ?: "")
        }
    }

    suspend fun confirmarConteo(countId: String): RespuestaHttp {
        val venueId = secureStorage.venueId ?: return RespuestaHttp(SIN_VENUE, "No venue")
        return try {
            val base = venueBaseUrl(venueId) ?: return RespuestaHttp(SIN_VENUE, "No venue")
            val request = Request.Builder()
                .url("$base/inventory/stock-counts/$countId/confirm")
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
            withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                RespuestaHttp(response.code, response.body?.string() ?: "")
            }
        } catch (e: Exception) {
            Log.e("📦", "❌ Confirm stock count error: ${e.message}")
            RespuestaHttp(0, e.message ?: "")
        }
    }

    /** Envoltura histórica de [confirmarConteo] con forma de `Result`. Ver [updateStockCount]. */
    suspend fun confirmStockCount(countId: String): Result<Unit> {
        val r = confirmarConteo(countId)
        return if (r.code in 200..299) {
            Log.d("📦", "✅ Stock count confirmed: $countId")
            Result.success(Unit)
        } else {
            Log.e("📦", "❌ Confirm stock count failed (${r.code}): ${r.body}")
            Result.failure(Exception("Error al confirmar conteo (${r.code})"))
        }
    }

    // MARK: - Avance y cancelación del conteo

    /**
     * PUT incremental del avance (sin nota: un envío incremental no puede pisar la nota del
     * cajero). Devuelve el código TAL CUAL — quien llama lo clasifica con
     * `ConteoEnCurso.clasificarEnvio`, que distingue reintentar de rechazo y de conflicto.
     */
    override suspend fun enviarAvance(
        venueId: String,
        countId: String,
        items: List<StockCountItem>,
        expectedRevision: Int,
    ): RespuestaHttp =
        // De fondo: se dispara sola mientras el cajero teclea y al reconectar, así que un 403 no
        // puede abrir el teclado del PIN de gerente encima de otra pantalla. El rechazo lo cuenta
        // la pantalla del conteo vía `ConteoEnCurso.clasificarEnvio(403) = RECHAZADO`.
        putStockCount(
            venueId,
            countId,
            items,
            note = null,
            expectedRevision = expectedRevision,
            deFondo = true,
        )

    override suspend fun enviarAvance(
        venueId: String,
        countId: String,
        items: List<StockCountItem>,
        expectedRevision: Int,
        envio: EnvioDeConteo,
    ): RespuestaHttp = putStockCount(venueId, countId, items, note = null, expectedRevision = expectedRevision, deFondo = true, envio = envio)

    suspend fun enviarAvance(countId: String, items: List<StockCountItem>): RespuestaHttp {
        val venueId = secureStorage.venueId ?: return RespuestaHttp(SIN_VENUE, "No venue")
        return putStockCount(venueId, countId, items, note = null, expectedRevision = null, deFondo = true)
    }

    /** POST …/cancel. El llamador clasifica con `ConteoEnCurso.clasificarCancelacion`. */
    override suspend fun cancelStockCount(
        venueId: String,
        countId: String,
        expectedRevision: Int,
    ): RespuestaHttp = cancelarConteo(venueId, countId, expectedRevision, envio = null)

    override suspend fun cancelStockCount(
        venueId: String,
        countId: String,
        expectedRevision: Int,
        envio: EnvioDeConteo,
    ): RespuestaHttp = cancelarConteo(venueId, countId, expectedRevision, envio)

    private suspend fun cancelarConteo(
        venueId: String,
        countId: String,
        expectedRevision: Int,
        envio: EnvioDeConteo?,
    ): RespuestaHttp {
        return try {
            val base = venueBaseUrl(venueId) ?: return RespuestaHttp(SIN_VENUE, "No venue")
            val body = json.encodeToString(EscrituraConRevisionRequest(expectedRevision, envio?.writeId, envio?.seq))
            val request = Request.Builder()
                .url("$base/inventory/stock-counts/$countId/cancel")
                // De fondo por lo mismo que `enviarAvance`: la cancelación también se reproduce al
                // reconectar, sin nadie mirando. Su rechazo lo cuenta `clasificarCancelacion`.
                .marcarDeFondo(true)
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                RespuestaHttp(response.code, response.body?.string() ?: "")
            }
        } catch (e: Exception) {
            Log.e("📦", "❌ Cancel stock count error: ${e.message}")
            RespuestaHttp(0, e.message ?: "")
        }
    }

    suspend fun cancelStockCount(countId: String): RespuestaHttp {
        val venueId = secureStorage.venueId ?: return RespuestaHttp(SIN_VENUE, "No venue")
        return try {
            val base = venueBaseUrl(venueId) ?: return RespuestaHttp(SIN_VENUE, "No venue")
            val request = Request.Builder()
                .url("$base/inventory/stock-counts/$countId/cancel")
                .marcarDeFondo(true)
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
            withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                RespuestaHttp(response.code, response.body?.string() ?: "")
            }
        } catch (e: Exception) {
            Log.e("📦", "❌ Cancel stock count error: ${e.message}")
            RespuestaHttp(0, e.message ?: "")
        }
    }

    // MARK: - Purchase Orders

    suspend fun fetchPurchaseOrders(cliente: OkHttpClient = client): Result<Unit> {
        val base = venueBaseUrl() ?: return Result.failure(IllegalStateException("Sin venue activo"))
        val venueId = secureStorage.venueId ?: return Result.failure(IllegalStateException("Sin venue activo"))
        val carga = cargaDeOrdenes.incrementAndGet()

        return try {
            val request = Request.Builder()
                .url("$base/purchase-orders")
                .build()

            val (responseCode, body) = withContext(Dispatchers.IO) {
                val response = cliente.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }
            Log.d("📦", "PO response: HTTP $responseCode, body length=${body.length}")
            if (responseCode in 200..299 && body.isNotEmpty()) {
                val result = json.decodeFromString<PurchaseOrdersResponse>(body)
                val orders = result.resolved
                _purchaseOrders.value = orders

                // Cache to Room
                val entities = orders.map { it.toEntity() }
                purchaseOrderDao.deleteForVenue(venueId)
                purchaseOrderDao.insertAll(entities)
                Log.d("📦", "✅ Loaded ${orders.size} purchase orders")
                marcarCargaDeOrdenes(venueId, carga, fallo = false)
                Result.success(Unit)
            } else {
                Log.e("📦", "❌ Purchase orders fetch failed: HTTP $responseCode")
                // Un 503 con la lista vacía también enseña lo guardado, no sólo un corte de red (Codex D2 r1 #1). Si ya hay lista,
                // se queda: puede traer una recepción más nueva que la copia guardada. Se revisa DESPUÉS de leer: otra carga pudo
                // llenarla mientras tanto (Codex D2 r2 #1).
                val guardadas = leerOrdenesGuardadas(venueId)
                currentCoroutineContext().ensureActive()
                if (esLaUltimaCarga(venueId, carga) && _purchaseOrders.value.isEmpty() && guardadas != null) {
                    _purchaseOrders.value = guardadas
                }
                marcarCargaDeOrdenes(venueId, carga, fallo = true)
                Result.failure(Exception("Purchase orders HTTP $responseCode"))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Cancelar la carga (salir de la sección) no es un fallo: no prende el aviso (Codex D2 r1 #4).
            throw e
        } catch (e: Exception) {
            // Un GET cancelado puede terminar con el tiempo agotado: sigue siendo una cancelación (Codex D2 r2 #3).
            currentCoroutineContext().ensureActive()
            Log.e("📦", "❌ Purchase orders fetch error: ${e.message}")
            // Fall back to cached data — la UI se llena del caché, pero el fetch FALLÓ
            // y el gate no debe sellar su reloj (spec refresco §4.3). Sólo si es la última carga: una vieja que agota su
            // espera no pisa la lista que otra ya trajo (Codex D2 r3 #1).
            val guardadas = leerOrdenesGuardadas(venueId)
            currentCoroutineContext().ensureActive()
            if (esLaUltimaCarga(venueId, carga) && guardadas != null) _purchaseOrders.value = guardadas
            marcarCargaDeOrdenes(venueId, carga, fallo = true)
            Result.failure(e)
        }
    }

    /**
     * Sólo la carga más reciente, y en la misma sucursal, escribe el aviso: una respuesta tardía (de la sucursal anterior o de
     * una carga más vieja de ésta) no lo prende ni lo apaga (Codex D2 r1 #3 y r2 #2).
     */
    private fun esLaUltimaCarga(venueId: String, carga: Long): Boolean =
        cargaDeOrdenes.get() == carga && secureStorage.venueId == venueId

    private fun marcarCargaDeOrdenes(venueId: String, carga: Long, fallo: Boolean) {
        if (esLaUltimaCarga(venueId, carga)) _purchaseOrdersLoadFailed.value = fallo
    }

    /** La copia guardada de las órdenes, sin escribirla en la lista; `null` si no se pudo leer. */
    private suspend fun leerOrdenesGuardadas(venueId: String): List<PurchaseOrder>? =
        try {
            // Una sola lectura: el Flow de Room nunca termina, y con collect toda recarga sin red se quedaba esperando para
            // siempre (también la de «La orden cambió», hz:b269897f:D1 codex r5 #3).
            purchaseOrderDao.getByVenue(venueId).first().map { it.toDomain() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("📦", "❌ Cache read error: ${e.message}")
            null
        }

    /**
     * hz:77bc0e80:D54 — lo ya pedido de estos artículos en otras órdenes abiertas de la sucursal. Se pide al servidor cada vez
     * (nunca de un guardado) y sólo informa: si falla, quien llama no enseña nada. Va «de fondo» para que un 403 no abra el
     * diálogo de permisos encima de la hoja. Cada id va como producto y como insumo (la hoja no distingue), y cancelar a quien
     * llama corta la petición en curso (cerrar la hoja no deja trabajo de red).
     */
    suspend fun fetchYaPedido(ids: List<String>): Result<List<ArticuloYaPedido>> {
        val base = venueBaseUrl() ?: return Result.failure(IllegalStateException("Sin venue activo"))
        val articulos = ids.filter { it.isNotBlank() }.distinct()
        if (articulos.isEmpty()) return Result.success(emptyList())
        return try {
            Result.success(
                articulos.chunked(YA_PEDIDO_POR_CONSULTA).flatMap { lote ->
                    val url = "$base/purchase-orders/on-order".toHttpUrl().newBuilder()
                        .addQueryParameter("productIds", lote.joinToString(","))
                        .addQueryParameter("rawMaterialIds", lote.joinToString(","))
                        .build()
                    val body = cuerpoOCancela(clienteDelAviso.newCall(Request.Builder().url(url).marcarDeFondo(true).build()))
                    json.decodeFromString<YaPedidoResponse>(body).data
                },
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("📦", "Ya pedido: no se pudo consultar (${e.message})")
            Result.failure(e)
        }
    }

    /**
     * El aviso «Ya pedido» es opcional: si su consulta falla (un 500, un corte), sólo no hay aviso. No mueve la bandera
     * «Sin conexión» de toda la app (Codex r5 #3); mismo recorte que las escrituras de reservas, el resto del cliente se queda.
     */
    private val clienteDelAviso by lazy {
        client.newBuilder()
            .apply { interceptors().removeAll { it is com.avoqado.pos.core.data.network.ConnectivityInterceptor } }
            .build()
    }

    /** El cuerpo de una respuesta 2xx. Si cancelan la corrutina, se cancela la llamada: no se queda esperando al servidor. */
    private suspend fun cuerpoOCancela(call: okhttp3.Call): String = kotlinx.coroutines.suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                if (cont.isActive) cont.resumeWith(Result.failure(e))
            }

            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                val resultado = runCatching {
                    response.use { r ->
                        if (!r.isSuccessful) throw java.io.IOException("Ya pedido HTTP ${r.code}")
                        r.body?.string().orEmpty()
                    }
                }
                if (cont.isActive) cont.resumeWith(resultado)
            }
        })
    }

    /**
     * Update the status of a purchase order.
     * @param poId Purchase order ID
     * @param status New status (DRAFT, SENT, PARTIALLY_RECEIVED, RECEIVED, CANCELLED)
     */
    suspend fun updatePurchaseOrderStatus(
        poId: String,
        status: String,
        sello: Long? = null,
        /** El `updatedAt` que vio la persona (Codex r9 #2): si el panel cambió la orden, el SERVIDOR contesta 409 y no la envía. */
        version: String? = null,
    ): Result<PurchaseOrder?> {
        val base = venueBaseUrl()
            ?: return Result.failure(Exception("No venue selected"))
        val sucursal = secureStorage.venueId

        return try {
            val requestBody = org.json.JSONObject().put("status", status)
                .apply { if (version != null) put("updatedAt", version) }
                .toString().toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("$base/purchase-orders/$poId/status")
                .put(requestBody)
                .conSello(sello)
                .build()

            val (code, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

            if (code in 200..299) {
                Log.d("📦", "✅ PO status updated: $poId -> $status")
                // hz:99a60f18:D1: la orden que devuelve trae su versión nueva y si se le puede mandar el correo al proveedor. Va a la lista
                // y a la copia local en el momento; la lista completa NO se espera (Codex r8 #7: con la red lenta, «Enviar orden» se
                // quedaba girando tras el «sí» del SERVIDOR y, si la lista fallaba, la ficha no se enteraba de que ya se envió).
                val devuelta = ordenDeLaRespuesta(body, poId)
                // Codex r9 #7: si mientras viajaba entró otra persona o cambió la sucursal, el acuse no se pinta en la lista de la otra.
                val mismaSesion = (sello == null || secureStorage.generacion == sello) && secureStorage.venueId == sucursal
                if (devuelta != null && mismaSesion) ponerOrdenDelAcuse(body, poId)
                Result.success(devuelta)
            } else {
                Log.e("📦", "❌ Update PO status failed: $code - $body")
                // El motivo del SERVIDOR («Esta orden del reorden…», «No se puede cambiar…») es lo que la persona tiene que leer.
                val mensaje = extractApiMessage(body, fallback = "No se pudo cambiar el estado de la orden ($code)")
                Result.failure(if (code == 409) OrdenCambiada(mensaje) else Exception(mensaje))
            }
        } catch (e: Exception) {
            Log.e("📦", "❌ Update PO status error: ${e.message}")
            Result.failure(e)
        }
    }

    // MARK: - Recepción (hz:b269897f:D1, camino D)

    /**
     * Pone en la lista (y en Room) la orden que trae una respuesta del SERVIDOR: sólo con `success: true` y el id de ESTA orden. Si no
     * está en la lista (la lista es la página 1), la agrega arriba para que «Abre la orden» se pueda hacer (Codex r14 #7).
     */
    private fun ordenDeLaRespuesta(body: String, poId: String): PurchaseOrder? = try {
        val respuesta = org.json.JSONObject(body)
        if (!respuesta.optBoolean("success", false)) null
        else json.decodeFromString(PurchaseOrder.serializer(), respuesta.getJSONObject("data").toString()).takeIf { it.id == poId }
    } catch (_: Exception) {
        null
    }

    private suspend fun ponerOrdenDelAcuse(body: String, poId: String): Boolean {
        val orden = ordenDeLaRespuesta(body, poId) ?: return false
        _purchaseOrders.update { lista ->
            if (lista.any { it.id == orden.id }) lista.map { if (it.id == orden.id) orden else it } else listOf(orden) + lista
        }
        try {
            purchaseOrderDao.insert(orden.toEntity())
        } catch (e: Exception) {
            Log.e("📦", "❌ Cache PO error: ${e.message}")
        }
        return true
    }

    /**
     * Tras «La orden cambió» o una respuesta perdida: recarga la lista y relee ESTA orden. Lo que decide si el aviso puede mandar a
     * abrirla es la orden con `success: true`, no la lista: un 200 `{}` de la lista contaba como recargada (Codex r14 #7).
     */
    // Con el SERVIDOR colgado, «Recibir» daba vueltas 90 s: 30 del envío y 30 + 30 de las dos relecturas (full-testing en aparato,
    // 8-dic). Rendirse pronto no duplica: cada renglón lleva sus «Ya recibidos», y un envío que entra tarde hace que la recaptura
    // choque con «La orden cambió». Peor caso ahora: 15 + 6 + 6 s.
    /**
     * hz:99a60f18:D1: manda el alta con llave. [cuerpo] es el JSON de [NuevaOrdenDeCompra] tal cual lo armó el ViewModel, y reintentar
     * es llamar otra vez con el mismo texto: si la primera sí entró, el SERVIDOR devuelve la misma orden. Sale con el [sello] de quien
     * la capturó: si mientras tanto entró otra persona, no sale. No guarda nada en el aparato: eso lo decide quien llama
     * ([guardarOrdenCreada]).
     */
    suspend fun crearOrden(cuerpo: String, sello: Long): DesenlaceDeAlta {
        val base = venueBaseUrl() ?: return DesenlaceDeAlta.NoSalio
        val request = Request.Builder()
            .url("$base/purchase-orders")
            .post(cuerpo.toRequestBody("application/json".toMediaType()))
            .conSello(sello)
            .build()
        return try {
            val (code, body) = withContext(Dispatchers.IO) {
                clienteDelEnvio.newCall(request).execute().use { it.code to (it.body?.string() ?: "") }
            }
            val respuesta = try {
                org.json.JSONObject(body)
            } catch (_: Exception) {
                null
            }
            when {
                code in 200..299 && respuesta?.optBoolean("success", false) == true ->
                    DesenlaceDeAlta.Creada(json.decodeFromString(PurchaseOrder.serializer(), respuesta.getJSONObject("data").toString()))
                // Sólo un 4xx con el texto del SERVIDOR dice «no se creó». Un 408 o un 429 no prueban nada: con la llave, reintentar es seguro.
                code in 400..499 && code != 408 && code != 429 && respuesta?.has("message") == true ->
                    DesenlaceDeAlta.Rechazada(extractApiMessage(body, fallback = "No se pudo crear la orden ($code)"))
                else -> DesenlaceDeAlta.EnDuda
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("📦", "❌ Alta de orden: ${e.message}")
            if (e is SesionCambiada || nuncaSalio(e)) DesenlaceDeAlta.NoSalio else DesenlaceDeAlta.EnDuda
        }
    }

    /** La orden recién creada: arriba de la lista, en la copia local, y la lista se recarga. */
    suspend fun guardarOrdenCreada(orden: PurchaseOrder) {
        if (orden.venueId != venueIdActual()) return // Codex r7 #14: la de otra sucursal no entra a esta lista.
        _purchaseOrders.update { lista -> listOf(orden) + lista.filterNot { it.id == orden.id } }
        try {
            purchaseOrderDao.insert(orden.toEntity())
        } catch (e: Exception) {
            Log.e("📦", "❌ Cache PO error: ${e.message}")
        }
        fetchPurchaseOrders()
    }

    /** hz:99a60f18:D1: el costo sugerido de cada artículo, en tandas de 100 (el tope del SERVIDOR). */
    suspend fun costosSugeridos(supplierId: String?, ids: List<String>): Result<List<CostoSugerido>> {
        val base = venueBaseUrl() ?: return Result.failure(IllegalStateException("Sin venue activo"))
        return try {
            Result.success(
                ids.distinct().chunked(100).flatMap { tanda ->
                    val url = "$base/purchase-orders/costos-sugeridos".toHttpUrl().newBuilder()
                        .addQueryParameter("ids", tanda.joinToString(","))
                        .apply { supplierId?.let { addQueryParameter("supplierId", it) } }
                        .build()
                    val (code, body) = withContext(Dispatchers.IO) {
                        client.newCall(Request.Builder().url(url).build()).execute().use { it.code to (it.body?.string() ?: "") }
                    }
                    if (code !in 200..299) error(extractApiMessage(body, fallback = "No se pudieron calcular los costos ($code)"))
                    json.decodeFromString(CostosSugeridosResponse.serializer(), body).data
                },
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("📦", "❌ Costos sugeridos: ${e.message}")
            Result.failure(e)
        }
    }

    private val clienteDelEnvio by lazy { client.newBuilder().callTimeout(15, java.util.concurrent.TimeUnit.SECONDS).build() }
    private val clienteDeRelectura by lazy { client.newBuilder().callTimeout(6, java.util.concurrent.TimeUnit.SECONDS).build() }

    private suspend fun releerLaOrden(base: String, poId: String): Boolean {
        // La orden se relee aunque falle la lista (Codex r16 #5): la lista puede fallar por OTRA orden que no se deja leer, y esta
        // orden quedaría sin poderse abrir. Si llega, va arriba de la lista.
        fetchPurchaseOrders(clienteDeRelectura)
        return try {
            val body = withContext(Dispatchers.IO) {
                clienteDeRelectura.newCall(Request.Builder().url("$base/purchase-orders/$poId").build()).execute().use { r ->
                    if (r.isSuccessful) r.body?.string() else null
                }
            } ?: return false
            ponerOrdenDelAcuse(body, poId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /**
     * hz:99a60f18:D1: la orden como la tiene el SERVIDOR ahora, con su versión y lo del correo al proveedor (la lista no lo trae). Va a la
     * lista y a la copia local. Sin red, null: la ficha se queda con lo que ya enseña. Con [sello], sale con esa sesión y, si al volver
     * ya entró otra persona o se cambió de sucursal, no escribe nada (Codex r8 #8).
     */
    suspend fun leerOrden(poId: String, sello: Long? = null): PurchaseOrder? {
        val base = venueBaseUrl() ?: return null
        val sucursal = secureStorage.venueId
        return try {
            val body = withContext(Dispatchers.IO) {
                clienteDeRelectura.newCall(Request.Builder().url("$base/purchase-orders/$poId").conSello(sello).build()).execute().use { r ->
                    if (r.isSuccessful) r.body?.string() else null
                }
            } ?: return null
            if ((sello != null && secureStorage.generacion != sello) || secureStorage.venueId != sucursal) return null
            if (ponerOrdenDelAcuse(body, poId)) ordenDeLaRespuesta(body, poId) else null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * hz:99a60f18:D1 (founder, «A»): «Mandar por correo». [llave] es de ESTA confirmación: «Reintentar» la repite y el SERVIDOR manda la
     * misma petición con la misma llave del proveedor de correo, así que al proveedor no le llega dos veces. [version] es el `updatedAt`
     * que vio quien confirma: si la orden cambió, no sale. [correo] es la dirección que vio (Codex r8 #1): si el proveedor cambió de
     * correo, no sale a la nueva. Sale con el [sello] de quien tocó.
     */
    suspend fun mandarCorreo(
        poId: String,
        llave: String,
        version: String,
        correo: String,
        sello: Long,
    ): DesenlaceDelCorreo {
        val base = venueBaseUrl() ?: return DesenlaceDelCorreo.NoSalio(SIN_CONEXION_CORREO, reintentar = true)
        val cuerpo = org.json.JSONObject().put("confirmationKey", llave).put("updatedAt", version).put("correo", correo).toString()
        val request = Request.Builder()
            .url("$base/purchase-orders/$poId/email")
            .post(cuerpo.toRequestBody("application/json".toMediaType()))
            .conSello(sello)
            .build()
        return try {
            val (code, body) = withContext(Dispatchers.IO) {
                clienteDelEnvio.newCall(request).execute().use { it.code to (it.body?.string() ?: "") }
            }
            val respuesta = runCatching { org.json.JSONObject(body) }.getOrNull()
            val data = respuesta?.takeIf { code in 200..299 && it.optBoolean("success", false) }?.optJSONObject("data")
            when {
                data?.optString("estado") == "ENVIADO" -> DesenlaceDelCorreo.Enviado(data.optString("correo"))
                // Codex r9 #5: «Reintentar» sólo si quedó en duda. Un «no salió» del SERVIDOR ya terminó: repetir la misma
                // llave contestaría lo mismo; quien quiera mandarlo otra vez toca «Mandar por correo» y va con otra.
                data != null -> DesenlaceDelCorreo.NoSalio(
                    data.optString("mensaje").ifBlank { EN_DUDA_CORREO },
                    reintentar = data.optString("estado") == "EN_DUDA",
                    deLaLlave = true,
                )
                // Codex r11 #6: el primer intento pudo salir y ya no se puede repetir igual. Nunca «no salió»: la ventana dice «no se
                // confirmó», sin «Reintentar», y la ficha se pone al día.
                respuesta?.optString("code") == "PURCHASE_ORDER_EMAIL_UNCONFIRMED" -> DesenlaceDelCorreo.NoSalio(
                    extractApiMessage(body, fallback = EN_DUDA_CORREO),
                    reintentar = false,
                    ordenCambio = true,
                    enDuda = true,
                )
                // Un 4xx con texto del SERVIDOR es un «no» de negocio: reintentar lo mismo no cambia nada.
                code in 400..499 && code != 408 && code != 429 && respuesta?.has("message") == true -> DesenlaceDelCorreo.NoSalio(
                    extractApiMessage(body, fallback = "No se pudo mandar el correo ($code)"),
                    reintentar = false,
                    // La orden cambió: la ficha se pone al día.
                    ordenCambio = respuesta.optString("code") == "PURCHASE_ORDER_CHANGED",
                )
                else -> DesenlaceDelCorreo.NoSalio(EN_DUDA_CORREO, reintentar = true)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("📦", "❌ Correo de la orden: ${e.message}")
            when (e) {
                is SesionCambiada -> DesenlaceDelCorreo.NoSalio("Cambió la cuenta: el correo no salió.", reintentar = false)
                // Se acabó el tiempo esperando la respuesta (también el `callTimeout`): la petición pudo llegar.
                is java.io.InterruptedIOException -> DesenlaceDelCorreo.NoSalio(SIN_RESPUESTA_CORREO, reintentar = true)
                else -> DesenlaceDelCorreo.NoSalio(SIN_CONEXION_CORREO, reintentar = true)
            }
        }
    }

    /**
     * Receive items for a purchase order.
     *
     * Cada renglón lleva los «Ya recibidos» que vio quien capturó: el SERVIDOR los compara bajo el candado y, si la orden cambió, contesta
     * «La orden cambió» sin escribir. Por eso la tablet no guarda el envío ni lo repite: si la respuesta se pierde, relee la orden y la
     * enseña como quedó; volver a capturar sobre lo que ya entró choca solo (hz:b269897f:D1, camino D, founder 8-dic). El número de envío
     * (`Idempotency-Key`) es nuevo en cada toque y sólo cubre el reintento que OkHttp hace dentro de la misma llamada.
     * @param poId Purchase order ID
     * @param items List of items with purchaseOrderItemId, receivedQuantity and quantityReceivedBefore
     */
    suspend fun receivePurchaseOrder(
        poId: String,
        items: List<ReceiveItemRequest>,
        confirmarRepetida: Boolean = false,
    ): Result<Unit> {
        val base = venueBaseUrl()
            ?: return Result.failure(Exception("No venue selected"))
        suspend fun noSupimos(): Result<Unit> =
            releerLaOrden(base, poId).let { Result.failure(RecepcionYaResuelta(if (it) NO_SUPIMOS_SI_SE_GUARDO else NO_SUPIMOS_SIN_RECARGA, it)) }

        return try {
            val requestBody = json.encodeToString(
                ReceivePORequest.serializer(),
                ReceivePORequest(items = items, confirmarRepetida = true.takeIf { confirmarRepetida }),
            ).toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("$base/purchase-orders/$poId/receive")
                .header("Idempotency-Key", java.util.UUID.randomUUID().toString())
                .post(requestBody)
                .build()

            val (code, body) = withContext(Dispatchers.IO) {
                val response = clienteDelEnvio.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

            // Sólo el SERVIDOR dice «entró»: un 2xx con `success: true`. Una página de un intermediario o un JSON sin él no
            // prueba nada (r4 #4, r5 #3, r6 #5).
            val exito = try {
                org.json.JSONObject(body).optBoolean("success", false)
            } catch (_: Exception) {
                false
            }
            if (code in 200..299 && exito) {
                Log.d("📦", "✅ PO items received: $poId")
                // La orden del acuse se guarda YA: si la recarga falla, la lista no vuelve a «Recibido: 0» (r6 #1).
                ponerOrdenDelAcuse(body, poId)
                fetchPurchaseOrders()
                return Result.success(Unit)
            }
            Log.e("📦", "❌ Receive PO failed: $code - $body")
            val delServidor = try {
                org.json.JSONObject(body).takeIf { it.has("message") || it.has("error") }
            } catch (_: Exception) {
                null
            }
            if (delServidor == null || code in 200..299 || code >= 500 || code == 408 || code == 429) return noSupimos()
            // No entró nada: se recarga la lista y la pantalla vuelve a ella. Lo capturado se descarta y se vuelve a capturar sobre la
            // orden al día (hz:b269897f:D1, como NetSuite y Business Central).
            if (delServidor.optString("code") == "RECEIVE_ORDER_CHANGED") {
                return releerLaOrden(base, poId).let { Result.failure(RecepcionYaResuelta(if (it) LA_ORDEN_CAMBIO else LA_ORDEN_CAMBIO_SIN_RECARGA, it)) }
            }
            // «¿Son otras?»: no entró nada y la pregunta sale YA, sin releer la orden (Codex r20 #2: la relectura la retrasaba). Sólo
            // sale si el «Ya recibidos» de cada renglón mandado es el del SERVIDOR, así que la hoja ya está al día en ellos; otro
            // renglón atrasado choca con «La orden cambió» cuando se capture.
            if (delServidor.optString("code") == "RECEIVE_LOOKS_REPEATED") {
                return Result.failure(RecepcionRepetida(textoDeRepetida(delServidor)))
            }
            // Cualquier otro rechazo del SERVIDOR: no entró; la hoja sigue abierta con lo capturado y el motivo.
            Result.failure(Exception(extractApiMessage(body, fallback = "Error al recibir mercancía ($code)")))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("📦", "❌ Receive PO error: ${e.message}")
            noSupimos()
        }
    }

    // MARK: - Inventory Transfers

    /** De una en una: con dos lecturas a la vez, la que salió primero podía llegar al final y pisar lo nuevo. */
    private val lecturaDeTransferencias = Mutex()

    suspend fun fetchTransfers(): Result<Unit> = lecturaDeTransferencias.withLock { leerTransferencias() }

    private suspend fun leerTransferencias(): Result<Unit> {
        val base = venueBaseUrl() ?: return Result.failure(IllegalStateException("Sin venue activo"))
        val venueId = secureStorage.venueId ?: return Result.failure(IllegalStateException("Sin venue activo"))

        return try {
            val request = Request.Builder()
                .url("$base/transfers")
                .build()

            val (responseCode, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }
            Log.d("📦", "Transfer response: HTTP $responseCode, body length=${body.length}")
            if (responseCode in 200..299 && body.isNotEmpty()) {
                val result = json.decodeFromString<TransfersResponse>(body)
                val transferList = result.resolved
                _transfers.value = transferList

                // Cache to Room
                val entities = transferList.map { it.toEntity() }
                inventoryTransferDao.deleteForVenue(venueId)
                inventoryTransferDao.insertAll(entities)
                Log.d("📦", "✅ Loaded ${transferList.size} transfers")
                Result.success(Unit)
            } else {
                Log.e("📦", "❌ Transfers fetch failed: HTTP $responseCode")
                // Un error del servidor tampoco vacía la lista: sin esto decía «Sin transferencias».
                loadCachedTransfers()
                Result.failure(Exception("Transfers HTTP $responseCode"))
            }
        } catch (e: Exception) {
            Log.e("📦", "❌ Transfers fetch error: ${e.message}")
            // Fall back to cached data — fetch fallido igual (ver fetchPurchaseOrders).
            loadCachedTransfers()
            Result.failure(e)
        }
    }

    /**
     * Create a new inventory transfer.
     * @param fromLocationName Source location name
     * @param toLocationName Destination location name
     * @param items List of transfer items
     * @param notes Optional notes
     * @return The created InventoryTransfer, or failure
     */
    suspend fun createTransfer(
        fromLocationName: String,
        toLocationName: String,
        items: List<CreateTransferItemRequest>,
        notes: String? = null,
    ): Result<InventoryTransfer> {
        val base = venueBaseUrl()
            ?: return Result.failure(Exception("No venue selected"))

        return try {
            val requestBody = json.encodeToString(
                CreateTransferRequest.serializer(),
                CreateTransferRequest(
                    fromLocationName = fromLocationName,
                    toLocationName = toLocationName,
                    items = items,
                    notes = notes,
                ),
            ).toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("$base/transfers")
                .post(requestBody)
                .build()

            val (code, body) = enviarTransferencia(request)

            if (code in 200..299 && body.isNotEmpty()) {
                val transfer = json.decodeFromString<InventoryTransfer>(body)
                // Cache to Room
                inventoryTransferDao.insert(transfer.toEntity())
                // Refresh the list
                fetchTransfers()
                Log.d("📦", "✅ Transfer created: ${transfer.id}")
                Result.success(transfer)
            } else {
                Log.e("📦", "❌ Create transfer failed: $code - $body")
                Result.failure(rechazoDeTransferencia(code, body, "Error al crear transferencia ($code)"))
            }
        } catch (e: Exception) {
            Log.e("📦", "❌ Create transfer error: ${e.message}")
            Result.failure(fallaDeTransferencia(e))
        }
    }

    /**
     * Update the status of an inventory transfer.
     * @param transferId Transfer ID
     * @param status New status (DRAFT, IN_TRANSIT, COMPLETED, CANCELLED)
     */
    suspend fun updateTransferStatus(transferId: String, status: String, fromStatus: String): Result<Unit> {
        val base = venueBaseUrl()
            ?: return Result.failure(Exception("No venue selected"))

        return try {
            val requestBody = json.encodeToString(
                CambioDeTransferencia.serializer(),
                CambioDeTransferencia(status = status, fromStatus = fromStatus),
            ).toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("$base/transfers/$transferId/status")
                .put(requestBody)
                .build()

            val (code, body) = enviarTransferencia(request)

            if (code in 200..299) {
                // Hecho sólo si el servidor contesta ESA transferencia en el estado pedido: un 2xx de un intermediario no lo es.
                val dato = json.parseToJsonElement(body).jsonObject["data"]?.jsonObject
                check(dato?.get("id")?.jsonPrimitive?.contentOrNull == transferId && dato["status"]?.jsonPrimitive?.contentOrNull == status) {
                    "2xx sin confirmación"
                }
                Log.d("📦", "✅ Transfer status updated: $transferId -> $status")
                // Refresh the list to get the latest state
                fetchTransfers()
                Result.success(Unit)
            } else {
                Log.e("📦", "❌ Update transfer status failed: $code - $body")
                Result.failure(rechazoDeTransferencia(code, body, "Error al actualizar estado ($code)"))
            }
        } catch (e: Exception) {
            Log.e("📦", "❌ Update transfer status error: ${e.message}")
            Result.failure(fallaDeTransferencia(e))
        }
    }

    /**
     * Un envío que cambia una transferencia. El interceptor de RED sólo corre con la conexión ya abierta: si no corrió, nada pudo
     * llegar al servidor («Sin conexión»); si corrió y no hubo respuesta, no se sabe qué quedó guardado.
     */
    private suspend fun enviarTransferencia(request: Request): Pair<Int, String> = withContext(Dispatchers.IO) {
        var salio = false
        val cliente = client.newBuilder().addNetworkInterceptor { salio = true; it.proceed(it.request()) }.build()
        try {
            cliente.newCall(request).execute().use { it.code to (it.body?.string() ?: "") }
        } catch (e: IOException) {
            throw IOException(if (!salio) TRANSFERENCIA_SIN_CONEXION else TRANSFERENCIA_SIN_CONFIRMAR, e)
        }
    }

    private fun rechazoDeTransferencia(code: Int, body: String, respaldo: String): Exception = when {
        // Con 5xx o 408 pudo guardarse antes de fallar.
        code >= 500 || code == 408 -> Exception(TRANSFERENCIA_SIN_CONFIRMAR)
        code == 403 && RespuestaProhibida.esRechazoDeAcceso(body) -> RechazoYaAvisado()
        // Con los demás 4xx el servidor dijo que no, y por qué.
        else -> Exception(ServerErrorText.fromResponseBody(body, respaldo))
    }

    /** Una falla del envío ya trae su texto; cualquier otra pasó con la respuesta en la mano: no se sabe qué quedó. */
    private fun fallaDeTransferencia(e: Exception): Exception = e as? IOException ?: Exception(TRANSFERENCIA_SIN_CONFIRMAR, e)

    private suspend fun loadCachedTransfers() {
        val venueId = secureStorage.venueId ?: return
        try {
            // Una sola lectura, como en las órdenes de compra: el Flow de Room nunca termina.
            _transfers.value = inventoryTransferDao.getByVenue(venueId).first().map { it.toDomain() }
        } catch (e: Exception) {
            Log.e("📦", "❌ Cache read error: ${e.message}")
        }
    }

    // MARK: - Suppliers

    suspend fun fetchSuppliers(): Result<Unit> {
        val venueId = secureStorage.venueId ?: return Result.failure(IllegalStateException("Sin sesión"))
        val token = secureStorage.accessToken ?: return Result.failure(IllegalStateException("Sin sesión"))

        return try {
            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/venues/$venueId/suppliers?active=true")
                .header("Authorization", "Bearer $token")
                .build()

            val (responseCode, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }
            Log.d("📦", "Suppliers response: HTTP $responseCode, body length=${body.length}")
            if (responseCode == 404) {
                // Some venues/environments may not expose suppliers yet — ausencia
                // por diseño, no un fallo de red: cuenta como éxito para el gate.
                _suppliers.value = emptyList()
                Log.d("📦", "ℹ️ Suppliers endpoint not available for this venue")
                return Result.success(Unit)
            }
            if (responseCode in 200..299 && body.isNotEmpty()) {
                // Backend may return {"data": [...]} or bare array [...]
                val suppliers = try {
                    json.decodeFromString<SuppliersResponse>(body).data
                } catch (_: Exception) {
                    json.decodeFromString<List<Supplier>>(body)
                }
                _suppliers.value = suppliers
                Log.d("📦", "✅ Loaded ${suppliers.size} suppliers")
                Result.success(Unit)
            } else {
                Log.w("📦", "⚠️ Suppliers fetch failed: HTTP $responseCode")
                Result.failure(Exception("Suppliers HTTP $responseCode"))
            }
        } catch (e: Exception) {
            Log.e("📦", "❌ Suppliers fetch error: ${e.message}")
            Result.failure(e)
        }
    }

    private fun extractApiMessage(body: String, fallback: String): String {
        if (body.isBlank()) return fallback
        return try {
            val obj = org.json.JSONObject(body)
            obj.optString("message").takeIf { it.isNotBlank() }
                ?: obj.optString("error").takeIf { it.isNotBlank() }
                ?: fallback
        } catch (_: Exception) {
            fallback
        }
    }

    // MARK: - Entity Mapping

    private fun PurchaseOrder.toEntity(): PurchaseOrderEntity {
        return PurchaseOrderEntity(
            id = id,
            venueId = venueId,
            supplierName = supplierName,
            status = status,
            notes = notes,
            expectedDate = expectedDate,
            itemsJson = json.encodeToString(items),
            createdAt = createdAt,
            createdByName = createdByName,
        )
    }

    private fun PurchaseOrderEntity.toDomain(): PurchaseOrder {
        val items: List<PurchaseOrderItem> = itemsJson?.let {
            try {
                json.decodeFromString(it)
            } catch (_: Exception) {
                emptyList()
            }
        } ?: emptyList()

        return PurchaseOrder(
            id = id,
            venueId = venueId,
            supplierName = supplierName,
            status = status,
            notes = notes,
            expectedDate = expectedDate,
            items = items,
            createdAt = createdAt,
            createdByName = createdByName,
        )
    }

    private fun InventoryTransfer.toEntity(): InventoryTransferEntity {
        return InventoryTransferEntity(
            id = id,
            venueId = venueId,
            fromLocationName = fromLocationName,
            toLocationName = toLocationName,
            status = status,
            notes = notes,
            itemsJson = json.encodeToString(items),
            createdAt = createdAt,
            createdByName = createdByName,
        )
    }

    private fun InventoryTransferEntity.toDomain(): InventoryTransfer {
        val items: List<TransferItem> = itemsJson?.let {
            try {
                json.decodeFromString(it)
            } catch (_: Exception) {
                emptyList()
            }
        } ?: emptyList()

        return InventoryTransfer(
            id = id,
            venueId = venueId,
            fromLocationName = fromLocationName,
            toLocationName = toLocationName,
            status = status,
            notes = notes,
            items = items,
            createdAt = createdAt,
            createdByName = createdByName,
        )
    }
}
