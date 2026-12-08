package com.avoqado.pos.inventory.data

import android.util.Log
import com.avoqado.pos.BuildConfig
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.ServerErrorText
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

// MARK: - API Request Models

@Serializable
data class CreatePurchaseOrderRequest(
    val supplierName: String,
    val items: List<CreatePOItemRequest>,
    val notes: String? = null,
    val expectedDeliveryDate: String? = null,
)

@Serializable
data class CreatePOItemRequest(
    val productId: String,
    val productName: String,
    val orderedQuantity: Int,
    val unitCost: Double? = null,
)

@Serializable
private data class UpdateStatusRequest(
    val status: String,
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
 * Un «Confirmar recepcion» que todavía no tiene respuesta definitiva del SERVIDOR (hz:a66e7173:D1, familia 2a v11).
 *
 * Viaja con el mismo número (`Idempotency-Key`) en cada reintento o corrección: si el primero ya entró, el SERVIDOR contesta
 * «ya entró» y no suma otra vez. `enDuda` = algún envío con ese número terminó sin respuesta definitiva (sin red, tiempo
 * agotado, 5xx, 408, 429 o una respuesta sin el cuerpo JSON del SERVIDOR). Se guarda en el aparato antes de mandarse
 * (hz:b269897f:D1, Codex r4 #1): si la app muere, al abrirla vuelve en duda, con «Confirmar». Hay UNO por orden en la tablet,
 * sea quien sea el que entre (Codex r10 #1): con otra persona dentro, la orden sigue sin «Recibir mercancía» y el aviso dice quién
 * lo capturó (`quienNombre`); confirmarlo repite el mismo envío con el mismo número. Separarlo por persona (r8 #4) dejaba que otra
 * persona volviera a capturar lo que ya había entrado. Guarda su sucursal (Codex r11 #1): sólo se confirma desde ella; desde otra, el
 * SERVIDOR contestaría «no encontrada» sin mirar el número y la tablet la soltaría aunque hubiera entrado.
 */
@Serializable
data class RecepcionPendiente(
    val poId: String,
    val llave: String,
    val items: List<ReceiveItemRequest>,
    val enDuda: Boolean = false,
    val quien: String? = null,
    val quienNombre: String? = null,
    val venueId: String? = null,
)

/**
 * El SERVIDOR ya resolvió ese número (409 «ya entró con otras cantidades» u «orden cambió»): la orden abierta quedó vieja.
 * La pantalla sale a la lista, ya recargada, para que nadie vuelva a confirmar con otro número (Codex 2a r4 #1 y #2).
 */
class RecepcionYaResuelta(message: String) : Exception(message)

/** Tras «La orden cambió» la captura se descarta: la pantalla vuelve a la lista con este aviso (hz:b269897f:D1). */
const val LA_ORDEN_CAMBIO =
    "Alguien más cambió esta orden mientras capturabas: se borró tu captura. Vuelve a abrirla y captura lo que llegó."

/** Si tras el 409 la lista no se pudo recargar, abrir la orden enseñaría lo de antes: el aviso lo dice (Codex r7 #5). */
const val NO_SE_PUDO_RECARGAR =
    "No se pudo cargar cómo quedó: cuando vuelva la conexión, desliza la lista hacia abajo para actualizarla y vuelve a abrirla."

const val LA_ORDEN_CAMBIO_SIN_RECARGA =
    "Alguien más cambió esta orden mientras capturabas: se borró tu captura. " + NO_SE_PUDO_RECARGAR

const val RECEPCION_DE_OTRA_SUCURSAL =
    "Esta recepción se capturó en otra sucursal: entra a esa sucursal para confirmarla. Sigue guardada; no se suma dos veces."

const val ORDEN_POR_RELEER =
    "Esta orden cambió y todavía no se pudo cargar cómo quedó: desliza la lista hacia abajo para actualizarla y vuelve a abrirla."

const val RECEPCION_YA_SE_ESTA_MANDANDO =
    "Esta recepción ya se está mandando desde esta tablet: espera a que termine."

const val NO_SE_GUARDO_LA_RECEPCION =
    "No se pudo guardar la recepción en el aparato, así que no se mandó. Vuelve a tocar «Confirmar recepcion»."

/** El envío puede haber entrado o no: se reintenta con el mismo número. */
class RecepcionEnDuda : Exception(
    "No se pudo confirmar. Vuelve a tocar «Confirmar recepcion»: si ya entró, no se suma dos veces.",
)

@Serializable
private data class ReceivePORequest(
    val items: List<ReceiveItemRequest>,
)

@Serializable
data class CreateTransferRequest(
    val fromLocationName: String,
    val toLocationName: String,
    val items: List<CreateTransferItemRequest>,
    val notes: String? = null,
)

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

    // El SERVIDOR negó la lista de compras (4xx) y todavía no la vuelve a dar: ninguna orden se queda abierta con la copia del aparato
    // (hz:b269897f:D1, Codex r9 #4 y r10 #5: por la lista no, una orden válida puede caer fuera de la primera página).
    private val _comprasNegadas = MutableStateFlow(false)
    val comprasNegadas: StateFlow<Boolean> = _comprasNegadas.asStateFlow()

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
        _comprasNegadas.value = false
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
    private val ultimaConsultaDeCompras = java.util.concurrent.atomic.AtomicLong(0)
    /** La última lectura de compras que publicó una lista buena, y para quién quedó la negativa (Codex r12 #4). */
    private val ultimaCompraBuena = java.util.concurrent.atomic.AtomicLong(0)
    @Volatile private var negadaPara: String? = null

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

    suspend fun fetchPurchaseOrders(): Result<Unit> {
        val base = venueBaseUrl() ?: return Result.failure(IllegalStateException("Sin venue activo"))
        val venueId = secureStorage.venueId ?: return Result.failure(IllegalStateException("Sin venue activo"))
        // Sólo la lectura más nueva de esta sucursal publica una lista (Codex r11 #4): un 200 viejo no repone lo que un 403 vació. Un
        // 4xx sí vale aunque llegue tarde, salvo que una lectura posterior ya haya traído una lista buena: si la más nueva falló por
        // red, el 403 de la anterior es lo último que dijo el SERVIDOR (Codex r12 #4). La negativa se queda hasta una lectura buena
        // (sin red no se enseña la copia del aparato); la de otra persona se olvida al leer.
        val estaConsulta = ultimaConsultaDeCompras.incrementAndGet()
        val sucursal = generacionDeSucursal.get()
        fun vigente() = estaConsulta == ultimaConsultaDeCompras.get() && sucursal == generacionDeSucursal.get()
        val quien = secureStorage.userId
        if (negadaPara != quien) _comprasNegadas.value = false

        return try {
            val request = Request.Builder()
                .url("$base/purchase-orders")
                .build()

            val (responseCode, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }
            Log.d("📦", "PO response: HTTP $responseCode, body length=${body.length}")
            val negadaAhora = responseCode in 400..499 && sucursal == generacionDeSucursal.get() &&
                estaConsulta > ultimaCompraBuena.get() && quien == secureStorage.userId
            if (!vigente() && !negadaAhora) return Result.success(Unit) // ya salió una lectura más nueva: ésa publica
            if (responseCode in 200..299 && body.isNotEmpty()) {
                val result = json.decodeFromString<PurchaseOrdersResponse>(body)
                val orders = result.resolved
                _purchaseOrders.value = orders
                ultimaCompraBuena.set(estaConsulta)
                _comprasNegadas.value = false
                _ordenesPorReleer.value = emptySet()

                // Cache to Room
                val entities = orders.map { it.toEntity() }
                purchaseOrderDao.deleteForVenue(venueId)
                purchaseOrderDao.insertAll(entities)
                Log.d("📦", "✅ Loaded ${orders.size} purchase orders")
                Result.success(Unit)
            } else {
                Log.e("📦", "❌ Purchase orders fetch failed: HTTP $responseCode")
                // La copia del aparato también con el SERVIDOR caído (5xx), no sólo sin red: una orden recién creada se guarda en Room
                // y debe seguir viéndose (hz:b269897f:D1 codex r6 #5). Con un 4xx (401, 403, 404) no: la copia es por sucursal y
                // enseñaría las órdenes que guardó otro usuario de la tablet sin permiso de verlas (Codex r7 #7).
                // Y con el 4xx se vacía lo que ya estaba en pantalla: una copia que se cargó con un 503 no se queda (Codex r8 #5).
                if (responseCode !in 400..499) {
                    if (!_comprasNegadas.value) loadCachedPurchaseOrders()
                } else {
                    _purchaseOrders.value = emptyList()
                    negadaPara = quien
                    _comprasNegadas.value = true
                }
                Result.failure(Exception("Purchase orders HTTP $responseCode"))
            }
        } catch (e: Exception) {
            Log.e("📦", "❌ Purchase orders fetch error: ${e.message}")
            if (!vigente()) return Result.success(Unit)
            // Fall back to cached data — la UI se llena del caché, pero el fetch FALLÓ
            // y el gate no debe sellar su reloj (spec refresco §4.3). Con la negativa del SERVIDOR en pie, no (Codex r12 #4).
            if (!_comprasNegadas.value) loadCachedPurchaseOrders()
            Result.failure(e)
        }
    }

    /**
     * Create a new purchase order.
     * @param supplierName Supplier name
     * @param items List of items with productId, productName, orderedQuantity, unitCost
     * @param notes Optional notes
     * @param expectedDeliveryDate Optional expected delivery date (ISO-8601 string)
     * @return The created PurchaseOrder, or null on failure
     */
    suspend fun createPurchaseOrder(
        supplierName: String,
        items: List<CreatePOItemRequest>,
        notes: String? = null,
        expectedDeliveryDate: String? = null,
    ): Result<PurchaseOrder> {
        val base = venueBaseUrl()
            ?: return Result.failure(Exception("No venue selected"))

        return try {
            val requestBody = json.encodeToString(
                CreatePurchaseOrderRequest.serializer(),
                CreatePurchaseOrderRequest(
                    supplierName = supplierName,
                    items = items,
                    notes = notes,
                    expectedDeliveryDate = expectedDeliveryDate,
                ),
            ).toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("$base/purchase-orders")
                .post(requestBody)
                .build()

            val (code, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

            if (code in 200..299 && body.isNotEmpty()) {
                // Response is wrapped: { success: true, data: { ... } }
                val jsonObj = org.json.JSONObject(body)
                val dataObj = jsonObj.optJSONObject("data") ?: jsonObj

                val notes = if (dataObj.has("notes") && !dataObj.isNull("notes")) {
                    dataObj.getString("notes")
                } else {
                    null
                }
                val expectedDate = if (dataObj.has("expectedDeliveryDate") && !dataObj.isNull("expectedDeliveryDate")) {
                    dataObj.getString("expectedDeliveryDate")
                } else {
                    null
                }

                val po = PurchaseOrder(
                    id = dataObj.getString("id"),
                    venueId = dataObj.getString("venueId"),
                    supplierName = dataObj.optJSONObject("supplier")?.optString("name")
                        ?: dataObj.optString("supplierName", ""),
                    status = dataObj.optString("status", "DRAFT"),
                    notes = notes,
                    expectedDate = expectedDate,
                    createdAt = dataObj.optString("orderDate", dataObj.optString("createdAt", "")),
                    createdByName = dataObj.optString("createdByName", ""),
                )

                // Cache to Room
                purchaseOrderDao.insert(po.toEntity())
                // Refresh the list
                fetchPurchaseOrders()
                Log.d("📦", "✅ Purchase order created: ${po.id}")
                Result.success(po)
            } else {
                Log.e("📦", "❌ Create PO failed: $code - $body")
                Result.failure(Exception("Error al crear orden de compra ($code)"))
            }
        } catch (e: Exception) {
            Log.e("📦", "❌ Create PO error: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * Update the status of a purchase order.
     * @param poId Purchase order ID
     * @param status New status (DRAFT, SENT, PARTIALLY_RECEIVED, RECEIVED, CANCELLED)
     */
    suspend fun updatePurchaseOrderStatus(poId: String, status: String): Result<Unit> {
        val base = venueBaseUrl()
            ?: return Result.failure(Exception("No venue selected"))

        return try {
            val requestBody = json.encodeToString(
                UpdateStatusRequest.serializer(),
                UpdateStatusRequest(status = status),
            ).toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("$base/purchase-orders/$poId/status")
                .put(requestBody)
                .build()

            val (code, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

            if (code in 200..299) {
                Log.d("📦", "✅ PO status updated: $poId -> $status")
                // Refresh the list to get the latest state
                fetchPurchaseOrders()
                Result.success(Unit)
            } else {
                Log.e("📦", "❌ Update PO status failed: $code - $body")
                Result.failure(Exception("Error al actualizar estado ($code)"))
            }
        } catch (e: Exception) {
            Log.e("📦", "❌ Update PO status error: ${e.message}")
            Result.failure(e)
        }
    }

    // MARK: - Recepción con número de envío (hz:a66e7173:D1, 2a)

    private val candadoDePendientes = Any()
    private val listaDePendientes = kotlinx.serialization.builtins.ListSerializer(RecepcionPendiente.serializer())

    // Las del disco vuelven EN DUDA, sin vencer nunca: la app murió sin saber si entraron (hz:b269897f:D1, Codex r4 #1). Sólo las
    // suelta una respuesta del SERVIDOR («entró», «ya entró» o «La orden cambió», también si la orden ya se cerró): con una vigencia,
    // al día siguiente volvía «Recibir mercancía» y recapturar lo mismo sumaba otra vez (Codex r7 #3).
    private val _recepcionesPendientes = MutableStateFlow<Map<String, RecepcionPendiente>>(
        try {
            json.decodeFromString(listaDePendientes, secureStorage.recepcionesPendientesJson() ?: "[]")
                .associate { it.poId to it.copy(enDuda = true) }
        } catch (_: Exception) {
            emptyMap()
        },
    )

    /** Los envíos de «Confirmar recepcion» sin respuesta definitiva, uno por orden de compra en la tablet (Codex r10 #1). */
    val recepcionesPendientes: StateFlow<Map<String, RecepcionPendiente>> = _recepcionesPendientes.asStateFlow()

    fun recepcionPendiente(poId: String) = _recepcionesPendientes.value[poId]

    // Las órdenes cuya recepción va en camino desde esta tablet, sea quien sea el que esté dentro (Codex r11 #5): el candado del
    // ViewModel se queda con quien salió, y quien entra veía «Confirmar» encendido mientras la copia de antes seguía viajando.
    private val _recepcionesEnVuelo = MutableStateFlow<Set<String>>(emptySet())

    // Las órdenes que cambiaron («La orden cambió») sin poder leer cómo quedaron (Codex r12 #5): no se capturan sobre la copia vieja
    // hasta que una lectura de la lista salga bien.
    private val _ordenesPorReleer = MutableStateFlow<Set<String>>(emptySet())
    val ordenesPorReleer: StateFlow<Set<String>> = _ordenesPorReleer.asStateFlow()
    val recepcionesEnVuelo: StateFlow<Set<String>> = _recepcionesEnVuelo.asStateFlow()

    /**
     * Guarda en el aparato cómo quedan los envíos pendientes y sólo entonces lo publica. `false` = el disco no lo guardó y, salvo
     * `publicarSiFalla`, nada cambia.
     */
    private fun cambiarPendientes(
        publicarSiFalla: Boolean = false,
        cambio: (Map<String, RecepcionPendiente>) -> Map<String, RecepcionPendiente>,
    ): Boolean = synchronized(candadoDePendientes) {
        val nuevo = cambio(_recepcionesPendientes.value)
        if (nuevo == _recepcionesPendientes.value) return true
        val guardado = try {
            secureStorage.guardarRecepcionesPendientesJson(
                // Lo que se guarda es lo que se mandó: la duda vive sólo en memoria (al abrir la app todas vuelven en duda).
                nuevo.values.takeIf { it.isNotEmpty() }?.let { v -> json.encodeToString(listaDePendientes, v.map { it.copy(enDuda = false) }) },
            )
            true
        } catch (e: Exception) {
            Log.e("📦", "❌ Recepción pendiente sin guardar en el aparato: ${e.message}")
            false
        }
        if (guardado || publicarSiFalla) _recepcionesPendientes.value = nuevo
        guardado
    }

    // Si el disco no la suelta se suelta igual en memoria: la que quede en el disco vuelve al abrir la app con «Confirmar», y el
    // SERVIDOR contesta «ya entró» o «La orden cambió» sin sumar.
    private fun soltarRecepcion(poId: String, llave: String) {
        cambiarPendientes(publicarSiFalla = true) { m -> if (m[poId]?.llave == llave) m - poId else m }
    }

    /** Reemplaza en la lista (y en Room) la orden que trae el acuse; si no se puede leer, se queda la recarga. */
    private suspend fun ponerOrdenDelAcuse(body: String) {
        val orden = try {
            json.decodeFromString(PurchaseOrder.serializer(), org.json.JSONObject(body).getJSONObject("data").toString())
        } catch (_: Exception) {
            return
        }
        _purchaseOrders.update { lista -> lista.map { if (it.id == orden.id) orden else it } }
        try {
            purchaseOrderDao.insert(orden.toEntity())
        } catch (e: Exception) {
            Log.e("📦", "❌ Cache PO error: ${e.message}")
        }
    }

    // Sólo en memoria: en el disco ya está desde antes del POST, y al abrir la app vuelve en duda.
    private fun ponerEnDuda(poId: String, llave: String) = synchronized(candadoDePendientes) {
        _recepcionesPendientes.update { m ->
            val p = m[poId]
            if (p?.llave == llave) m + (poId to p.copy(enDuda = true)) else m
        }
    }

    /**
     * Receive items for a purchase order.
     *
     * El envío pendiente se guarda ANTES de tocar la red; su número se reusa mientras no haya respuesta definitiva.
     * @param poId Purchase order ID
     * @param items List of items with purchaseOrderItemId and receivedQuantity
     */
    suspend fun receivePurchaseOrder(
        poId: String,
        items: List<ReceiveItemRequest>,
    ): Result<Unit> {
        val base = venueBaseUrl()
            ?: return Result.failure(Exception("No venue selected"))

        // Con un envío guardado, se repite ESE cuerpo con su número: otro cuerpo con el mismo número no se manda nunca
        // (Codex 2a r6 #2: la hoja abierta podía cambiar el 2 por 3).
        val previa = recepcionPendiente(poId)
        if (previa?.venueId != null && previa.venueId != secureStorage.venueId) {
            return Result.failure(Exception(RECEPCION_DE_OTRA_SUCURSAL))
        }
        val pendiente = previa ?: RecepcionPendiente(
            poId = poId,
            llave = java.util.UUID.randomUUID().toString(),
            items = items,
            enDuda = false,
            quien = secureStorage.userId,
            quienNombre = secureStorage.userFirstName,
            venueId = secureStorage.venueId,
        )
        synchronized(candadoDePendientes) {
            if (poId in _recepcionesEnVuelo.value) return Result.failure(Exception(RECEPCION_YA_SE_ESTA_MANDANDO))
            _recepcionesEnVuelo.value = _recepcionesEnVuelo.value + poId
        }

        return try {
            // Sin el número guardado en el aparato no se manda (hz:b269897f:D1, Codex r4 #1): la hoja sigue abierta con lo capturado.
            // Dentro del try: si cancelan la pantalla mientras se guarda, el catch lo deja en duda con «Confirmar» (Codex r7 #4).
            if (previa == null && !withContext(Dispatchers.IO) { cambiarPendientes { it + (poId to pendiente) } }) {
                return Result.failure(Exception(NO_SE_GUARDO_LA_RECEPCION))
            }
            val requestBody = json.encodeToString(
                ReceivePORequest.serializer(),
                ReceivePORequest(items = pendiente.items),
            ).toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("$base/purchase-orders/$poId/receive")
                .header("Idempotency-Key", pendiente.llave)
                .post(requestBody)
                .build()

            val (code, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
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
                soltarRecepcion(poId, pendiente.llave)
                // La orden del acuse se guarda YA: si la recarga falla, la lista no vuelve a «Recibido: 0» (r6 #1).
                ponerOrdenDelAcuse(body)
                fetchPurchaseOrders()
                return Result.success(Unit)
            }
            Log.e("📦", "❌ Receive PO failed: $code - $body")
            val delServidor = try {
                org.json.JSONObject(body).takeIf { it.has("message") || it.has("error") }
            } catch (_: Exception) {
                null
            }
            if (delServidor == null || code in 200..299 || code >= 500 || code == 408 || code == 429) {
                ponerEnDuda(poId, pendiente.llave)
                return Result.failure(RecepcionEnDuda())
            }
            when (delServidor.optString("code")) {
                // No entró nada: se suelta el número, se recarga la lista y la pantalla vuelve a ella. Lo capturado se descarta y
                // se vuelve a capturar sobre la orden al día (hz:b269897f:D1, como NetSuite y Business Central).
                "RECEIVE_KEY_REUSED", "RECEIVE_ORDER_CHANGED" -> {
                    soltarRecepcion(poId, pendiente.llave)
                    val recargada = fetchPurchaseOrders().isSuccess
                    if (!recargada) _ordenesPorReleer.update { it + poId }
                    return Result.failure(
                        RecepcionYaResuelta(
                            when {
                                delServidor.optString("code") != "RECEIVE_ORDER_CHANGED" ->
                                    extractApiMessage(body, fallback = LA_ORDEN_CAMBIO) + if (recargada) "" else " $NO_SE_PUDO_RECARGAR"
                                recargada -> LA_ORDEN_CAMBIO
                                else -> LA_ORDEN_CAMBIO_SIN_RECARGA
                            },
                        ),
                    )
                }
                // Un rechazo suelta el número si prueba que ese envío no entró ni va a entrar (hz:b269897f:D1, Codex r8 #3 y r9 #2), igual
                // que el panel: sin duda previa, cualquiera (era la única copia y el SERVIDOR la rechazó); con duda, todo salvo 401 y 403,
                // que salen antes de revisar la constancia y no dicen nada de la copia anterior: ahí el envío se queda con su
                // «Confirmar» y el motivo. Guardarlo ante un rechazo que se repite (0.0004 t que queda en cero) dejaba la orden sin
                // «Recibir mercancía» para siempre.
                else -> if (!pendiente.enDuda || (code != 401 && code != 403)) {
                    soltarRecepcion(poId, pendiente.llave)
                    if (pendiente.enDuda) fetchPurchaseOrders()
                }
            }
            Result.failure(Exception(extractApiMessage(body, fallback = "Error al recibir mercancía ($code)")))
        } catch (e: kotlinx.coroutines.CancellationException) {
            ponerEnDuda(poId, pendiente.llave)
            throw e
        } catch (e: Exception) {
            Log.e("📦", "❌ Receive PO error: ${e.message}")
            ponerEnDuda(poId, pendiente.llave)
            Result.failure(RecepcionEnDuda())
        } finally {
            synchronized(candadoDePendientes) { _recepcionesEnVuelo.value = _recepcionesEnVuelo.value - poId }
        }
    }

    private suspend fun loadCachedPurchaseOrders() {
        val venueId = secureStorage.venueId ?: return
        try {
            // Una sola lectura: el Flow de Room nunca termina, y con collect toda recarga sin red se quedaba esperando para
            // siempre (también la de «La orden cambió», hz:b269897f:D1 codex r5 #3).
            _purchaseOrders.value = purchaseOrderDao.getByVenue(venueId).first().map { it.toDomain() }
        } catch (e: Exception) {
            Log.e("📦", "❌ Cache read error: ${e.message}")
        }
    }

    // MARK: - Inventory Transfers

    suspend fun fetchTransfers(): Result<Unit> {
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

            val (code, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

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
                Result.failure(Exception("Error al crear transferencia ($code)"))
            }
        } catch (e: Exception) {
            Log.e("📦", "❌ Create transfer error: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * Update the status of an inventory transfer.
     * @param transferId Transfer ID
     * @param status New status (DRAFT, IN_TRANSIT, COMPLETED, CANCELLED)
     */
    suspend fun updateTransferStatus(transferId: String, status: String): Result<Unit> {
        val base = venueBaseUrl()
            ?: return Result.failure(Exception("No venue selected"))

        return try {
            val requestBody = json.encodeToString(
                UpdateStatusRequest.serializer(),
                UpdateStatusRequest(status = status),
            ).toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("$base/transfers/$transferId/status")
                .put(requestBody)
                .build()

            val (code, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

            if (code in 200..299) {
                Log.d("📦", "✅ Transfer status updated: $transferId -> $status")
                // Refresh the list to get the latest state
                fetchTransfers()
                Result.success(Unit)
            } else {
                Log.e("📦", "❌ Update transfer status failed: $code - $body")
                Result.failure(Exception("Error al actualizar estado ($code)"))
            }
        } catch (e: Exception) {
            Log.e("📦", "❌ Update transfer status error: ${e.message}")
            Result.failure(e)
        }
    }

    private suspend fun loadCachedTransfers() {
        val venueId = secureStorage.venueId ?: return
        try {
            inventoryTransferDao.getByVenue(venueId).collect { entities ->
                _transfers.value = entities.map { it.toDomain() }
            }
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
