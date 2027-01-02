package com.avoqado.pos.articles.data

import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import com.avoqado.pos.pos.data.ProductoSinConfirmar
import com.avoqado.pos.core.data.network.RespuestaProhibida
import com.avoqado.pos.core.domain.RoleManager
import android.util.Log
import com.avoqado.pos.articles.data.model.AdminCoupon
import com.avoqado.pos.articles.data.model.AdminDiscount
import com.avoqado.pos.articles.data.model.ArticleCategory
import com.avoqado.pos.articles.data.model.ArticleSection
import com.avoqado.pos.articles.data.model.ArticleProduct
import com.avoqado.pos.articles.data.model.CreditPack
import com.avoqado.pos.articles.data.model.CreditPurchaseBalance
import com.avoqado.pos.articles.data.model.ModifierGroup
import com.avoqado.pos.articles.data.model.ProductOption
import com.avoqado.pos.articles.data.model.ProductOptionsListResponse
import com.avoqado.pos.articles.data.model.RawMaterial
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.EnvioConLlave
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.data.network.SesionCambiada
import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.core.data.network.conSello
import com.avoqado.pos.core.data.network.nuncaSalio
import com.avoqado.pos.pos.data.model.Product
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "📦 ArticlesRepo"
private val JSON_MEDIA = "application/json".toMediaType()

private val LECTURA_VIEJA = Result.failure<Unit>(IllegalStateException("Ya se sabe algo más nuevo"))

/** hz:212e7ce1:D2: la petición salió y no hubo respuesta. Al editar, «Guardar» otra vez manda lo mismo y no daña; una alta repetida sí crearía otra. */
internal const val NO_SABEMOS_SI_SE_GUARDO =
    "No sabemos si se guardó: se cortó la conexión o el servidor no contestó bien. Toca «Guardar» otra vez para confirmarlo."
internal const val NO_SABEMOS_SI_SE_CREO =
    "No sabemos si se creó: se cortó la conexión o el servidor no contestó bien. Búscalo en la lista antes de crearlo otra vez."
internal const val NO_SABEMOS_SI_SE_AGREGO =
    "No pudimos confirmar si se agregó el modificador. Cuando regrese la conexión, cierra y vuelve a abrir el grupo para revisarlo antes de guardar de nuevo."

/** Los avisos de «no sabemos»: la hoja no les pone el título «No se pudo guardar». */
internal val SIN_SABER = setOf(NO_SABEMOS_SI_SE_GUARDO, NO_SABEMOS_SI_SE_CREO, NO_SABEMOS_SI_SE_AGREGO, ProductoSinConfirmar.message)

/**
 * Mobile endpoints return either a bare array `[...]` OR an envelope `{success, data}`.
 * We support both shapes so a backend wrap/unwrap doesn't break the client.
 */
@Serializable
private data class ApiEnvelope<T>(val success: Boolean = true, val data: T)

/** Response of GET /mobile/venues/:id/customers/:cid/credit-balance. */
@Serializable
private data class CustomerBalanceEnvelope(
    val success: Boolean = true,
    val purchases: List<CreditPurchaseBalance> = emptyList(),
    /** hz:e681e423:D2: paquetes que la clienta ya compró hasta su máximo. Null = servidor viejo que no lo manda. */
    val packsAtLimit: List<String>? = null,
    /** El servidor no pudo revisar el máximo (Codex r4 #5): no se sabe si ya lo compró. */
    val packsAtLimitUnknown: Boolean? = null,
)

/**
 * El saldo de la clienta y los paquetes que ya no puede comprar (su máximo). Un servidor viejo no lo dice: conjunto vacío, se vende
 * como antes. Null = el servidor no pudo revisarlo: la ficha no vende uno con máximo.
 */
data class SaldoDelCliente(
    val compras: List<CreditPurchaseBalance>,
    val paquetesEnSuMaximo: Set<String>?,
)

private val jsonDelSaldo = Json { ignoreUnknownKeys = true }

internal fun saldoDeRespuesta(body: String): SaldoDelCliente {
    val sobre = jsonDelSaldo.decodeFromString(CustomerBalanceEnvelope.serializer(), body)
    val enSuMaximo = if (sobre.packsAtLimitUnknown == true) null else sobre.packsAtLimit.orEmpty().toSet()
    return SaldoDelCliente(sobre.purchases, enSuMaximo)
}

/** hz:16b4e757:D3: cómo terminó un toque en «Canjear». */
sealed interface ResultadoDeCanje {
    data object Hecho : ResultadoDeCanje

    /** Se mandó y no sabemos si quedó. Nunca es «falló»: tocar otra vez en la misma ventana lo confirma, sin descontar otro. */
    data object SinConfirmar : ResultadoDeCanje
    data object SinRed : ResultadoDeCanje

    /** No se descontó nada: a esa clienta ya se le descontó hace poco, y esta ventana no lo había enseñado. [texto]: quién y a qué hora. */
    data class Repetido(val texto: String, val ultimo: String) : ResultadoDeCanje
    data class Error(val mensaje: String) : ResultadoDeCanje
}

/** Lo que contestó el servidor al entregar un paquete. `code` null = no hubo respuesta. */
data class RespuestaDeEntrega(val code: Int?, val mensaje: String?)

@Singleton
class ArticlesRepository @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
    /** El catálogo que guarda el cobro (`ProductsRepository`): sin red, Artículos lo enseña en lectura (IVA plan 7). */
    private val payloadCache: PayloadCache,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val envio = EnvioConLlave(client)

    /**
     * Decode a response that may be either a bare array `[...]` or the
     * `{success, data:[...]}` envelope the mobile API uses. Picks based on
     * the first non-whitespace character so we don't need two code paths
     * everywhere.
     */
    private inline fun <reified T> decodeListEnvelope(body: String, itemSerializer: KSerializer<T>): List<T> {
        val first = body.firstOrNull { !it.isWhitespace() }
        return if (first == '[') {
            json.decodeFromString(kotlinx.serialization.builtins.ListSerializer(itemSerializer), body)
        } else {
            json.decodeFromString(
                ApiEnvelope.serializer(kotlinx.serialization.builtins.ListSerializer(itemSerializer)),
                body,
            ).data
        }
    }

    // MARK: - State Flows

    private val _products = MutableStateFlow<List<ArticleProduct>>(emptyList())
    val products: StateFlow<List<ArticleProduct>> = _products.asStateFlow()

    /** La lista vino del catálogo guardado porque no hubo red: Artículos lo DICE y sus fichas son de lectura (IVA plan 7). */
    private val _vistaSinConexion = MutableStateFlow(false)
    val vistaSinConexion: StateFlow<Boolean> = _vistaSinConexion.asStateFlow()

    private val _categories = MutableStateFlow<List<ArticleCategory>>(emptyList())
    val categories: StateFlow<List<ArticleCategory>> = _categories.asStateFlow()

    private val _modifierGroups = MutableStateFlow<List<ModifierGroup>>(emptyList())
    val modifierGroups: StateFlow<List<ModifierGroup>> = _modifierGroups.asStateFlow()

    private val _discounts = MutableStateFlow<List<AdminDiscount>>(emptyList())
    val discounts: StateFlow<List<AdminDiscount>> = _discounts.asStateFlow()

    private val _coupons = MutableStateFlow<List<AdminCoupon>>(emptyList())
    val coupons: StateFlow<List<AdminCoupon>> = _coupons.asStateFlow()

    private val _creditPacks = MutableStateFlow<List<CreditPack>>(emptyList())
    val creditPacks: StateFlow<List<CreditPack>> = _creditPacks.asStateFlow()

    private val _productOptions = MutableStateFlow<List<ProductOption>>(emptyList())
    val productOptions: StateFlow<List<ProductOption>> = _productOptions.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    fun setError(message: String) { _errorMessage.value = message }
    /** Item 15: errorMessage was never reset, so a 2nd identical failure never
     *  re-triggered the snackbar (LaunchedEffect only fires on value change). */
    fun clearError() { _errorMessage.value = null }

    // MARK: - Listas que el servidor le niega al puesto (hz:5fad4f26:D7)

    /**
     * Las listas que NUESTRO servidor le negó a quien está adentro por permisos (403 de `checkPermission`, no de plan ni de un
     * intermediario). Toda lectura de una lista de Artículos va de fondo, así que ese «no» ya no abre el aviso global: la
     * sección lo dice en su lugar. Se quita con una lectura buena o al cambiar la sesión.
     */
    private val _listasNegadas = MutableStateFlow<Set<ArticleSection>>(emptySet())
    val listasNegadas: StateFlow<Set<ArticleSection>> = _listasNegadas.asStateFlow()

    /**
     * ¿Es el «no» por el permiso de LECTURA de [lista], para quien sigue adentro? Si sí, la marca y contesta `true`. Otro 403
     * nuestro (sin acceso al negocio, plan) no culpa al puesto ni vacía la lista: queda el aviso genérico (Codex r1 de D7). Uno que
     * [llegoTarde] tampoco vacía nada: ya se sabe algo más nuevo.
     */
    private fun negadaAlPuesto(lista: ArticleSection, code: Int, body: String, sello: Long, turno: Long, vaciar: () -> Unit = {}): Boolean {
        val permiso = when (lista) {
            ArticleSection.DISCOUNTS -> "discounts:read"
            ArticleSection.COUPONS -> "coupons:read"
            ArticleSection.CREDIT_PACKS -> "creditPacks:read"
            // Productos, categorías y modificadores (`mobile.routes.ts`, `dashboard.routes.ts`).
            else -> "menu:read"
        }
        if (code != 403 || !RespuestaProhibida.esFaltaDePermiso(body, permiso) || !sigue(sello)) return false
        if (llegoTarde(lista, turno)) return true
        vaciar()
        _listasNegadas.update { it + lista }
        _lecturas.update { it + (lista to Lectura.Hecha) } // contestó: el «no» lo dice [listasNegadas]
        return true
    }

    private fun leida(lista: ArticleSection) {
        _listasNegadas.update { it - lista }
        _lecturas.update { it + (lista to Lectura.Hecha) }
    }

    // MARK: - Cómo va la lectura de cada lista (hz:00e03653:D16)

    /** Cómo acabó la última lectura de una lista. Sin ninguna (`null` en [lecturas]) es que todavía no contesta. */
    sealed interface Lectura {
        data object Hecha : Lectura
        data class Fallida(val fallo: FalloDeLectura) : Lectura
    }

    /**
     * Por qué está vacía una lista: porque se leyó y no hay nada, porque falló o porque aún no contesta. Sin internet,
     * «Modificadores» decía «No hay modificadores» a un negocio con cinco. Una por lista: [isLoading] es de todas, y al fallar una
     * apagaba el «cargando» de la que se estaba viendo. La sección lo dice en su lugar, sin otro aviso encima.
     */
    private val _lecturas = MutableStateFlow<Map<ArticleSection, Lectura>>(emptyMap())
    val lecturas: StateFlow<Map<ArticleSection, Lectura>> = _lecturas.asStateFlow()

    /** Devuelve el turno de esta lectura, para [llegoTarde]. */
    private fun empiezaLectura(lista: ArticleSection, vacia: Boolean): Long {
        _isLoading.value = vacia
        _lecturas.update { if (it[lista] is Lectura.Fallida) it - lista else it }
        return turnoDeLectura.incrementAndGet()
    }

    private val turnoDeLectura = java.util.concurrent.atomic.AtomicLong(0)
    private val ultimaPuesta = java.util.concurrent.ConcurrentHashMap<ArticleSection, Long>()

    /**
     * hz:212e7ce1:D2: ¿ya se sabe algo más nuevo que lo que trae esta lectura: otra que salió después, un «no» del SERVIDOR o un guardado que
     * entró ([releer])? Ponerla enseñaría lo viejo, y «Guardar» sin tocar ya no lo corregiría. Cuenta como fallo, para que quien insiste vuelva
     * a leer: dos lecturas a la vez no siempre se contestan en el orden en que salieron.
     */
    @Synchronized
    private fun llegoTarde(lista: ArticleSection, turno: Long): Boolean {
        if (turno < (ultimaPuesta[lista] ?: 0L)) return true
        ultimaPuesta[lista] = turno
        return false
    }

    /** Tras un guardado que entró: lo que se haya leído antes ya no se pone, aunque esta lectura falle. */
    private suspend fun releer(lista: ArticleSection, leer: suspend () -> Result<Unit>) {
        llegoTarde(lista, turnoDeLectura.incrementAndGet())
        leer()
    }

    /** [error] `null` = el SERVIDOR contestó, pero mal. */
    private fun sinCargar(lista: ArticleSection, sello: Long, vacia: Boolean, error: Exception? = null) {
        if (!vacia || !sigue(sello) || error is CancellationException || lista in _listasNegadas.value) return
        _lecturas.update { it + (lista to Lectura.Fallida(error?.let(FalloDeLectura::de) ?: FalloDeLectura.SERVIDOR)) }
    }

    // MARK: - Listas de quien salió (hz:5fad4f26:D4)

    /** La [SecureStorage.generacion] (quién está adentro y en qué sucursal) con la que se llenaron estas listas. */
    /**
     * El servidor le negó los productos a quien está adentro (un 403 NUESTRO, no de un intermediario): ya no se le enseña la
     * copia guardada del cobro aunque luego falle la red. Se apaga con una lectura buena o al cambiar la sesión (Codex r2 de D4).
     */
    @Volatile
    private var productosNegados = false

    /**
     * ¿Puede quien está adentro leer el menú? La copia guardada del cobro sólo se le enseña a quien la podría pedir
     * (`menu:read`, Codex r3 de D4). Una sesión vieja sin lista de permisos queda como antes. La regla es una sola en toda la
     * app: [RoleManager.canReadMenu] (D7).
     */
    private fun puedeLeerElMenu(): Boolean = RoleManager(secureStorage).canReadMenu

    private var generacionDeLasListas: Long? = null

    /**
     * Este repositorio vive lo que vive la app, así que sus listas sobrevivían a «Cambiar usuario» y al cambio de
     * sucursal: si a quien entraba el servidor le contestaba 403, veía las de quien salió (Codex r1 de D3). Cada carga
     * pasa por aquí antes de pedir nada; las pantallas que pintan sin pedir lo llaman al abrirse. `true` = se vaciaron.
     */
    @Synchronized
    fun vaciarSiCambioLaSesion(): Boolean {
        val actual = secureStorage.generacion
        val anterior = generacionDeLasListas
        generacionDeLasListas = actual
        if (anterior == null || anterior == actual) return false
        _products.value = emptyList()
        _categories.value = emptyList()
        _modifierGroups.value = emptyList()
        _discounts.value = emptyList()
        _coupons.value = emptyList()
        _creditPacks.value = emptyList()
        _productOptions.value = emptyList()
        _vistaSinConexion.value = false
        _errorMessage.value = null
        _isLoading.value = false
        _listasNegadas.value = emptySet()
        _lecturas.value = emptyMap()
        productosNegados = false
        Log.d(TAG, "🧹 Cambió la sesión: se vacían las listas de Artículos")
        return true
    }

    /** El sello con el que sale una carga: primero tira lo de quien salió. */
    @Synchronized
    private fun selloDeEstaCarga(): Long {
        vaciarSiCambioLaSesion()
        return secureStorage.generacion
    }

    /**
     * ¿Sigue adentro quien pidió esta carga? Una respuesta que llega cuando ya entró otra persona NO se publica: volvería a
     * llenar la lista que se acababa de vaciar (Codex r1 de D4).
     */
    private fun sigue(sello: Long): Boolean = secureStorage.generacion == sello

    // MARK: - Helpers

    private fun baseUrl(): String? {
        val venueId = secureStorage.venueId ?: return null
        return "${ApiConstants.BASE_URL}/mobile/venues/$venueId"
    }

    /**
     * Modifier groups are currently exposed under dashboard routes on the backend.
     * Keep Articles on mobile routes for other resources, but use dashboard for modifiers.
     */
    private fun modifierBaseUrl(): String? {
        val venueId = secureStorage.venueId ?: return null
        return "${ApiConstants.BASE_URL}/dashboard/venues/$venueId"
    }

    /**
     * Credit packs are served from dashboard routes on backend.
     */
    private fun creditPackBaseUrl(): String? {
        val venueId = secureStorage.venueId ?: return null
        return "${ApiConstants.BASE_URL}/dashboard/venues/$venueId"
    }

    private suspend fun executeRequest(request: Request): Pair<Int, String> =
        withContext(Dispatchers.IO) {
            val response = client.newCall(request).execute()
            // Ya contestó: que se corte lo demás no vuelve «no sabemos» a un rechazo ni a un guardado que entró (hz:212e7ce1:D2, Codex r3 #6 y
            // r4 #7). Una lista cortada sí es no haberla leído.
            val cuerpo = runCatching { response.body?.string() }.getOrElse { if (response.isSuccessful && request.method == "GET") throw it else null }
            response.code to (cuerpo ?: "")
        }

    /**
     * Marca una petición como "corre sola": su 403 no saca el modal global de
     * permisos ni abre el teclado del gerente. Se usa en las consultas que la
     * app dispara por su cuenta (precarga de una pantalla, reintento de una
     * cola), nunca en la acción que el usuario acaba de tocar.
     */
    private fun Request.Builder.markBackground(background: Boolean): Request.Builder = apply {
        if (background) {
            header(com.avoqado.pos.core.data.network.ForbiddenInterceptor.BACKGROUND_HEADER, "1")
        }
    }

    // MARK: - Products

    suspend fun fetchProducts(): Result<Unit> {
        val sello = selloDeEstaCarga()
        val url = baseUrl() ?: return Result.failure(IllegalStateException("Sin sucursal activa"))
        // Refresh de fondo silencioso: sin skeleton encima de datos buenos (spec refresco §6).
        val turno = empiezaLectura(ArticleSection.PRODUCTS, _products.value.isEmpty())

        return try {
            val request = Request.Builder()
                .url("$url/products")
                .get()
                .markBackground(true) // D7: toda lectura de una lista de Artículos va de fondo
                .build()

            val (code, body) = executeRequest(request)
            if (code in 200..299 && body.isNotEmpty()) {
                val list = decodeListEnvelope(body, ArticleProduct.serializer())
                if (!sigue(sello)) return Result.failure(IllegalStateException("Cambió la sesión"))
                if (llegoTarde(ArticleSection.PRODUCTS, turno)) return LECTURA_VIEJA
                _products.value = list
                _vistaSinConexion.value = false
                productosNegados = false
                leida(ArticleSection.PRODUCTS)
                Log.d(TAG, "✅ Loaded ${list.size} products")
                Result.success(Unit)
            } else {
                // Fallo tipado, datos previos INTACTOS; error visible sólo sin datos (spec §4.1/§6).
                Log.e(TAG, "❌ fetchProducts error: HTTP $code")
                val e = Exception("Products HTTP $code")
                // Un «no» de NUESTRO servidor no es «sin red»: se vacía la lista y no se enseña la copia guardada (Codex r1 y r2 de
                // D4). Un 403 de un intermediario (portal del WiFi, proxy) sí cuenta como sin red: no trae nuestro JSON. D7 (Codex
                // r2): «nuestro» es un rechazo de ACCESO reconocible (falta de permiso o del negocio), no cualquier JSON con `message`.
                // hz:4e87da3e:D4: un 401 «fue un relevo» (otra persona entró con su PIN) no niega nada a quien está: no vacía la lista.
                val negado = (code == 401 && !com.avoqado.pos.core.data.network.esRechazoPorRelevo(body)) ||
                    (code == 403 && RespuestaProhibida.esRechazoDeAcceso(body))
                if (negado && sigue(sello) && !llegoTarde(ArticleSection.PRODUCTS, turno)) {
                    productosNegados = true
                    _products.value = emptyList()
                    _vistaSinConexion.value = false
                }
                if (!negado && _products.value.isEmpty() && hidratarDelCatalogoGuardado(sello, turno)) return Result.failure(e)
                // D7: si el «no» es del puesto, la sección lo dice en su lugar; sin el aviso rojo encima.
                val delPuesto = negadaAlPuesto(ArticleSection.PRODUCTS, code, body, sello, turno)
                if (!delPuesto) sinCargar(ArticleSection.PRODUCTS, sello, _products.value.isEmpty())
                Result.failure(e)
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ fetchProducts exception: ${e.message}", e)
            // Sin red (IVA por producto, plan 7, spec §10): sin lista, se enseña el catálogo que ya guardó el cobro, con su IVA.
            // Es lectura: crear o editar sigue necesitando red. Nunca pisa una lista buena.
            if (_products.value.isEmpty() && hidratarDelCatalogoGuardado(sello, turno)) return Result.failure(e)
            sinCargar(ArticleSection.PRODUCTS, sello, _products.value.isEmpty(), e)
            Result.failure(e)
        } finally {
            if (sigue(sello)) _isLoading.value = false
        }
    }

    /** El catálogo que guardó el cobro (`ProductsRepository`, mismo endpoint), en lectura. `true` si había algo que enseñar. */
    private suspend fun hidratarDelCatalogoGuardado(sello: Long, turno: Long): Boolean {
        if (productosNegados || !sigue(sello) || !puedeLeerElMenu()) return false
        val venue = secureStorage.venueId ?: return false
        val guardado = payloadCache.load(PayloadCache.TYPE_PRODUCTS, venue) ?: return false
        val productos = runCatching {
            json.decodeFromString(kotlinx.serialization.builtins.ListSerializer(Product.serializer()), guardado.json)
        }.getOrNull().orEmpty()
        if (productos.isEmpty()) return false
        // Leer el disco suspende: si en medio entró otra persona o cambió la sucursal, esto ya no es de quien está adentro; y si ya se leyó
        // la lista del SERVIDOR, la copia no la pisa (hz:212e7ce1:D2, Codex r3 #5). No aparta el turno: la respuesta que venga en camino sí gana.
        if (productosNegados || !sigue(sello) || !puedeLeerElMenu() || turno < (ultimaPuesta[ArticleSection.PRODUCTS] ?: 0L)) return false
        _products.value = productos.map { it.aArticuloDeLectura() }
        _vistaSinConexion.value = true
        // Falló aunque haya qué enseñar: sin esto contaría como «sin leer» y cada refresco la pediría sin la pausa entre intentos.
        _lecturas.update { it + (ArticleSection.PRODUCTS to Lectura.Fallida(FalloDeLectura.SIN_RED)) }
        Log.w(TAG, "📴 Sin red: Artículos enseña el catálogo guardado (${productos.size} productos, hace ${guardado.ageMinutes} min)")
        return true
    }

    /**
     * hz:310453f8:D14: el SKU inventado de cada alta sin confirmar, por sucursal y contenido. Vive aquí (uno por app) porque la
     * pantalla se rehace al entrar otra persona: con un SKU nuevo, repetir el alta dejaba dos productos.
     */
    private val skusSinConfirmar = mutableMapOf<String, String>()

    suspend fun createProduct(productJson: String): Boolean {
        val url = baseUrl() ?: return false
        return try {
            var datos = json.parseToJsonElement(productJson) as JsonObject
            val alta = "$url|$datos"
            if ("sku" !in datos) {
                val sku = skusSinConfirmar.getOrPut(alta) { UUID.randomUUID().toString().take(8).uppercase() }
                datos = JsonObject(datos + ("sku" to JsonPrimitive(sku)))
            }
            // hz:310453f8:D14: con llave; si la respuesta se pierde, la repetición contesta lo que el SERVIDOR ya hizo.
            val desenlace = envio.post("$url/products", datos.toString(), confirma = { cuerpo ->
                runCatching { (json.parseToJsonElement(cuerpo) as JsonObject)["data"] is JsonObject }.getOrDefault(false)
            }) { conSello(secureStorage.generacion) }
            when (desenlace) {
                EnvioConLlave.Desenlace.SinConfirmar -> {
                    _errorMessage.value = ProductoSinConfirmar.message
                    false
                }
                is EnvioConLlave.Desenlace.NuncaSalio -> {
                    _errorMessage.value = "Sin conexión. Revisa la red e inténtalo de nuevo."
                    false
                }
                is EnvioConLlave.Desenlace.Respondio -> if (desenlace.codigo in 200..299) {
                    Log.d(TAG, "✅ Product created")
                    skusSinConfirmar.remove(alta)
                    fetchProducts()
                    true
                } else {
                    Log.e(TAG, "❌ createProduct error: HTTP ${desenlace.codigo}")
                    // «Ya lo tiene…, búscalo»: que la lista lo traiga. El motivo se escribe después.
                    if (desenlace.codigo == 409) fetchProducts()
                    _errorMessage.value = ServerErrorText.fromResponseBody(desenlace.cuerpo, "Error al crear producto")
                    false
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "❌ createProduct exception: ${e.message}", e)
            _errorMessage.value = motivoDelFallo(e, "Error al crear producto")
            false
        }
    }

    suspend fun updateProduct(productId: String, productJson: String): Boolean {
        val url = baseUrl() ?: return false
        return try {
            val body = productJson.toRequestBody(JSON_MEDIA)
            val request = Request.Builder()
                .url("$url/products/$productId")
                .put(body)
                .build()

            val (code, responseBody) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Product $productId updated")
                releer(ArticleSection.PRODUCTS) { fetchProducts() }
                true
            } else {
                Log.e(TAG, "❌ updateProduct error: HTTP $code")
                // hz:e8fc64b1:D7: «Ábrelo de nuevo para ver cómo quedó» pide la lista al día. Antes del motivo, para no pisarlo.
                if (ServerErrorText.mensajeYCodigo(responseBody).second == "PRODUCT_CHANGED") fetchProducts()
                _errorMessage.value = motivoDelRechazo(code, responseBody, "Error al actualizar producto", NO_SABEMOS_SI_SE_GUARDO)
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ updateProduct exception: ${e.message}", e)
            _errorMessage.value = motivoDelFallo(e, "Error al actualizar producto", NO_SABEMOS_SI_SE_GUARDO)
            false
        }
    }

    suspend fun deleteProduct(productId: String): Boolean {
        val url = baseUrl() ?: return false
        return try {
            val request = Request.Builder()
                .url("$url/products/$productId")
                .delete()
                .build()

            val (code, responseBody) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Product $productId deleted")
                releer(ArticleSection.PRODUCTS) { fetchProducts() }
                true
            } else {
                Log.e(TAG, "❌ deleteProduct error: HTTP $code")
                _errorMessage.value = ServerErrorText.fromResponseBody(responseBody, "Error al eliminar producto")
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ deleteProduct exception: ${e.message}", e)
            _errorMessage.value = motivoDelFallo(e, "Error al eliminar producto")
            false
        }
    }

    // MARK: - Categories

    suspend fun fetchCategories(): Result<Unit> {
        val sello = selloDeEstaCarga()
        val url = baseUrl() ?: return Result.failure(IllegalStateException("Sin sucursal activa"))
        // Refresh de fondo silencioso: sin skeleton encima de datos buenos (spec refresco §6).
        val turno = empiezaLectura(ArticleSection.CATEGORIES, _categories.value.isEmpty())

        return try {
            val request = Request.Builder()
                .url("$url/categories")
                .get()
                .markBackground(true) // D7: toda lectura de una lista de Artículos va de fondo
                .build()

            val (code, body) = executeRequest(request)
            if (code in 200..299 && body.isNotEmpty()) {
                val list = decodeListEnvelope(body, ArticleCategory.serializer())
                if (!sigue(sello)) return Result.failure(IllegalStateException("Cambió la sesión"))
                if (llegoTarde(ArticleSection.CATEGORIES, turno)) return LECTURA_VIEJA
                _categories.value = list
                leida(ArticleSection.CATEGORIES)
                Log.d(TAG, "✅ Loaded ${list.size} categories")
                Result.success(Unit)
            } else {
                // Fallo tipado, datos previos INTACTOS; error visible sólo sin datos (spec §4.1/§6).
                Log.e(TAG, "❌ fetchCategories error: HTTP $code")
                if (!negadaAlPuesto(ArticleSection.CATEGORIES, code, body, sello, turno) { _categories.value = emptyList() }) {
                    sinCargar(ArticleSection.CATEGORIES, sello, _categories.value.isEmpty())
                }
                Result.failure(Exception("Categories HTTP $code"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ fetchCategories exception: ${e.message}", e)
            sinCargar(ArticleSection.CATEGORIES, sello, _categories.value.isEmpty(), e)
            Result.failure(e)
        } finally {
            if (sigue(sello)) _isLoading.value = false
        }
    }

    suspend fun createCategory(categoryJson: String): Boolean {
        val url = baseUrl() ?: return false
        return try {
            val body = categoryJson.toRequestBody(JSON_MEDIA)
            val request = Request.Builder()
                .url("$url/categories")
                .post(body)
                .build()

            val (code, responseBody) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Category created")
                releer(ArticleSection.CATEGORIES) { fetchCategories() }
                true
            } else {
                Log.e(TAG, "❌ createCategory error: HTTP $code")
                _errorMessage.value = motivoDelRechazo(code, responseBody, "Error al crear categoría", NO_SABEMOS_SI_SE_CREO)
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ createCategory exception: ${e.message}", e)
            _errorMessage.value = motivoDelFallo(e, "Error al crear categoría", NO_SABEMOS_SI_SE_CREO)
            false
        }
    }

    suspend fun updateCategory(categoryId: String, categoryJson: String): Boolean {
        val url = baseUrl() ?: return false
        return try {
            val body = categoryJson.toRequestBody(JSON_MEDIA)
            val request = Request.Builder()
                .url("$url/categories/$categoryId")
                .patch(body)
                .build()

            val (code, responseBody) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Category $categoryId updated")
                releer(ArticleSection.CATEGORIES) { fetchCategories() }
                true
            } else {
                Log.e(TAG, "❌ updateCategory error: HTTP $code")
                _errorMessage.value = motivoDelRechazo(code, responseBody, "Error al actualizar categoría", NO_SABEMOS_SI_SE_GUARDO)
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ updateCategory exception: ${e.message}", e)
            _errorMessage.value = motivoDelFallo(e, "Error al actualizar categoría", NO_SABEMOS_SI_SE_GUARDO)
            false
        }
    }

    /**
     * hz:d5513640:D1: con `explain`, el SERVIDOR la rechaza con su porqué si todavía tiene productos, también los pausados, que esta lista no trae. Sin
     * él (apps viejas) sólo la apaga, y sus productos dejaban de venderse en la caja sin que nadie lo pidiera.
     */
    suspend fun deleteCategory(categoryId: String): Boolean {
        val url = baseUrl() ?: return false
        return try {
            val request = Request.Builder()
                .url("$url/categories/$categoryId?explain=true")
                .delete()
                .build()

            val (code, responseBody) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Category $categoryId deleted")
                releer(ArticleSection.CATEGORIES) { fetchCategories() }
                true
            } else {
                Log.e(TAG, "❌ deleteCategory error: HTTP $code")
                _errorMessage.value = ServerErrorText.fromResponseBody(responseBody, "Error al eliminar categoría")
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ deleteCategory exception: ${e.message}", e)
            _errorMessage.value = motivoDelFallo(e, "Error al eliminar categoría")
            false
        }
    }

    // MARK: - Modifier Groups

    suspend fun fetchModifierGroups(): Result<Unit> {
        val sello = selloDeEstaCarga()
        val url = modifierBaseUrl() ?: return Result.failure(IllegalStateException("Sin sucursal activa"))
        // Refresh de fondo silencioso: sin skeleton encima de datos buenos (spec refresco §6).
        val turno = empiezaLectura(ArticleSection.MODIFIERS, _modifierGroups.value.isEmpty())

        return try {
            val request = Request.Builder()
                .url("$url/modifier-groups")
                .get()
                .markBackground(true) // D7: toda lectura de una lista de Artículos va de fondo
                .build()

            val (code, body) = executeRequest(request)
            if (code in 200..299 && body.isNotEmpty()) {
                val list = decodeListEnvelope(body, ModifierGroup.serializer())
                if (!sigue(sello)) return Result.failure(IllegalStateException("Cambió la sesión"))
                if (llegoTarde(ArticleSection.MODIFIERS, turno)) return LECTURA_VIEJA
                _modifierGroups.value = list
                leida(ArticleSection.MODIFIERS)
                Log.d(TAG, "✅ Loaded ${list.size} modifier groups")
                Result.success(Unit)
            } else {
                // Fallo tipado, datos previos INTACTOS; error visible sólo sin datos (spec §4.1/§6).
                Log.e(TAG, "❌ fetchModifierGroups error: HTTP $code")
                if (!negadaAlPuesto(ArticleSection.MODIFIERS, code, body, sello, turno) { _modifierGroups.value = emptyList() }) {
                    sinCargar(ArticleSection.MODIFIERS, sello, _modifierGroups.value.isEmpty())
                }
                Result.failure(Exception("ModifierGroups HTTP $code"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ fetchModifierGroups exception: ${e.message}", e)
            sinCargar(ArticleSection.MODIFIERS, sello, _modifierGroups.value.isEmpty(), e)
            Result.failure(e)
        } finally {
            if (sigue(sello)) _isLoading.value = false
        }
    }

    suspend fun createModifierGroup(payload: String): Boolean {
        val url = modifierBaseUrl() ?: return false
        return try {
            val body = payload.toRequestBody(JSON_MEDIA)
            val request = Request.Builder()
                .url("$url/modifier-groups")
                .post(body)
                .build()

            val (code, responseBody) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Modifier group created")
                releer(ArticleSection.MODIFIERS) { fetchModifierGroups() }
                true
            } else {
                Log.e(TAG, "❌ createModifierGroup error: HTTP $code")
                _errorMessage.value = motivoDelRechazo(code, responseBody, "Error al crear grupo de modificadores", NO_SABEMOS_SI_SE_CREO)
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ createModifierGroup exception: ${e.message}", e)
            _errorMessage.value = motivoDelFallo(e, "Error al crear grupo de modificadores", NO_SABEMOS_SI_SE_CREO)
            false
        }
    }

    suspend fun updateModifierGroup(groupId: String, payload: String): Boolean {
        val url = modifierBaseUrl() ?: return false
        return try {
            val body = payload.toRequestBody(JSON_MEDIA)
            val request = Request.Builder()
                .url("$url/modifier-groups/$groupId")
                .patch(body)
                .build()

            val (code, responseBody) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Modifier group $groupId updated")
                releer(ArticleSection.MODIFIERS) { fetchModifierGroups() }
                true
            } else {
                Log.e(TAG, "❌ updateModifierGroup error: HTTP $code")
                _errorMessage.value = motivoDelRechazo(code, responseBody, "Error al actualizar grupo de modificadores", NO_SABEMOS_SI_SE_GUARDO)
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ updateModifierGroup exception: ${e.message}", e)
            _errorMessage.value = motivoDelFallo(e, "Error al actualizar grupo de modificadores", NO_SABEMOS_SI_SE_GUARDO)
            false
        }
    }

    suspend fun deleteModifierGroup(groupId: String): Boolean {
        val url = modifierBaseUrl() ?: return false
        return try {
            val request = Request.Builder()
                .url("$url/modifier-groups/$groupId")
                .delete()
                .build()

            val (code, _) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Modifier group $groupId deleted")
                releer(ArticleSection.MODIFIERS) { fetchModifierGroups() }
                true
            } else {
                Log.e(TAG, "❌ deleteModifierGroup error: HTTP $code")
                _errorMessage.value = "Error al eliminar grupo de modificadores"
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ deleteModifierGroup exception: ${e.message}", e)
            _errorMessage.value = "Error al eliminar grupo de modificadores"
            false
        }
    }

    // MARK: - Individual Modifiers

    /**
     * Devuelve el id que le dio el servidor al modificador; `null` si no se creó o no se puede confirmar (el motivo queda
     * en [errorMessage]).
     */
    suspend fun addModifierToGroup(groupId: String, payload: String): String? {
        val url = modifierBaseUrl() ?: return null
        var idCreado: String? = null
        val aceptado = try {
            val body = payload.toRequestBody(JSON_MEDIA)
            val request = Request.Builder()
                .url("$url/modifier-groups/$groupId/modifiers")
                .post(body)
                .build()

            val (code, responseBody) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Modifier added to group $groupId")
                releer(ArticleSection.MODIFIERS) { fetchModifierGroups() }
                idCreado = idEnLaRespuesta(responseBody)
                if (idCreado == null) {
                    // Un 2xx sin id casi siempre es un portal de WiFi o un proxy, no nuestra API. Si fuera nuestra, ya se
                    // creó: la persona tiene que revisarlo antes de reintentar, y no se sigue con los demás pasos.
                    _errorMessage.value = NO_SABEMOS_SI_SE_AGREGO
                }
                idCreado != null
            } else {
                Log.e(TAG, "❌ addModifierToGroup error: HTTP $code")
                _errorMessage.value = motivoDelRechazo(code, responseBody, "Error al agregar modificador", NO_SABEMOS_SI_SE_AGREGO)
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ addModifierToGroup exception: ${e.message}", e)
            _errorMessage.value = motivoDelFallo(e, "Error al agregar modificador", NO_SABEMOS_SI_SE_AGREGO)
            false
        }
        return idCreado.takeIf { aceptado }
    }

    private fun idEnLaRespuesta(body: String): String? = runCatching {
        ((json.parseToJsonElement(body) as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    }.getOrNull()

    suspend fun updateModifier(groupId: String, modifierId: String, payload: String): Boolean {
        val url = modifierBaseUrl() ?: return false
        return try {
            val body = payload.toRequestBody(JSON_MEDIA)
            val request = Request.Builder()
                .url("$url/modifier-groups/$groupId/modifiers/$modifierId")
                .patch(body)
                .build()

            val (code, responseBody) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Modifier $modifierId updated in group $groupId")
                releer(ArticleSection.MODIFIERS) { fetchModifierGroups() }
                true
            } else {
                Log.e(TAG, "❌ updateModifier error: HTTP $code")
                _errorMessage.value = motivoDelRechazo(code, responseBody, "Error al actualizar modificador", NO_SABEMOS_SI_SE_GUARDO)
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ updateModifier exception: ${e.message}", e)
            _errorMessage.value = motivoDelFallo(e, "Error al actualizar modificador", NO_SABEMOS_SI_SE_GUARDO)
            false
        }
    }

    // MARK: - Discounts

    suspend fun fetchDiscounts(): Result<Unit> {
        val sello = selloDeEstaCarga()
        val url = baseUrl() ?: return Result.failure(IllegalStateException("Sin sucursal activa"))
        // Refresh de fondo silencioso: sin skeleton encima de datos buenos (spec refresco §6).
        val turno = empiezaLectura(ArticleSection.DISCOUNTS, _discounts.value.isEmpty())

        return try {
            val request = Request.Builder()
                .url("$url/discounts")
                .get()
                .markBackground(true) // D7: toda lectura de una lista de Artículos va de fondo
                .build()

            val (code, body) = executeRequest(request)
            if (code in 200..299 && body.isNotEmpty()) {
                val list = decodeListEnvelope(body, AdminDiscount.serializer())
                if (!sigue(sello)) return Result.failure(IllegalStateException("Cambió la sesión"))
                if (llegoTarde(ArticleSection.DISCOUNTS, turno)) return LECTURA_VIEJA
                _discounts.value = list
                leida(ArticleSection.DISCOUNTS)
                Log.d(TAG, "✅ Loaded ${list.size} discounts")
                Result.success(Unit)
            } else {
                // Fallo tipado, datos previos INTACTOS; error visible sólo sin datos (spec §4.1/§6).
                Log.e(TAG, "❌ fetchDiscounts error: HTTP $code")
                if (!negadaAlPuesto(ArticleSection.DISCOUNTS, code, body, sello, turno) { _discounts.value = emptyList() }) {
                    sinCargar(ArticleSection.DISCOUNTS, sello, _discounts.value.isEmpty())
                }
                Result.failure(Exception("Discounts HTTP $code"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ fetchDiscounts exception: ${e.message}", e)
            sinCargar(ArticleSection.DISCOUNTS, sello, _discounts.value.isEmpty(), e)
            Result.failure(e)
        } finally {
            if (sigue(sello)) _isLoading.value = false
        }
    }

    suspend fun createDiscount(payload: String): Boolean {
        val url = baseUrl() ?: return false
        return try {
            val body = payload.toRequestBody(JSON_MEDIA)
            val request = Request.Builder()
                .url("$url/discounts")
                .post(body)
                .build()

            val (code, responseBody) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Discount created")
                releer(ArticleSection.DISCOUNTS) { fetchDiscounts() }
                true
            } else {
                Log.e(TAG, "❌ createDiscount error: HTTP $code")
                _errorMessage.value = motivoDelRechazo(code, responseBody, "Error al crear descuento", NO_SABEMOS_SI_SE_CREO)
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ createDiscount exception: ${e.message}", e)
            _errorMessage.value = motivoDelFallo(e, "Error al crear descuento", NO_SABEMOS_SI_SE_CREO)
            false
        }
    }

    suspend fun updateDiscount(discountId: String, payload: String): Boolean {
        val url = baseUrl() ?: return false
        return try {
            val body = payload.toRequestBody(JSON_MEDIA)
            val request = Request.Builder()
                .url("$url/discounts/$discountId")
                .put(body)
                .build()

            val (code, responseBody) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Discount $discountId updated")
                releer(ArticleSection.DISCOUNTS) { fetchDiscounts() }
                true
            } else {
                Log.e(TAG, "❌ updateDiscount error: HTTP $code")
                _errorMessage.value = motivoDelRechazo(code, responseBody, "Error al actualizar descuento", NO_SABEMOS_SI_SE_GUARDO)
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ updateDiscount exception: ${e.message}", e)
            _errorMessage.value = motivoDelFallo(e, "Error al actualizar descuento", NO_SABEMOS_SI_SE_GUARDO)
            false
        }
    }

    suspend fun deleteDiscount(discountId: String): Boolean {
        val url = baseUrl() ?: return false
        return try {
            val request = Request.Builder()
                .url("$url/discounts/$discountId")
                .delete()
                .build()

            val (code, _) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Discount $discountId deleted")
                releer(ArticleSection.DISCOUNTS) { fetchDiscounts() }
                true
            } else {
                Log.e(TAG, "❌ deleteDiscount error: HTTP $code")
                _errorMessage.value = "Error al eliminar descuento"
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ deleteDiscount exception: ${e.message}", e)
            _errorMessage.value = "Error al eliminar descuento"
            false
        }
    }

    // MARK: - Coupons

    suspend fun fetchCoupons(): Result<Unit> {
        val sello = selloDeEstaCarga()
        val url = baseUrl() ?: return Result.failure(IllegalStateException("Sin sucursal activa"))
        // Refresh de fondo silencioso: sin skeleton encima de datos buenos (spec refresco §6).
        val turno = empiezaLectura(ArticleSection.COUPONS, _coupons.value.isEmpty())

        return try {
            val request = Request.Builder()
                .url("$url/coupons")
                .get()
                .markBackground(true) // D7: toda lectura de una lista de Artículos va de fondo
                .build()

            val (code, body) = executeRequest(request)
            if (code in 200..299 && body.isNotEmpty()) {
                val list = decodeListEnvelope(body, AdminCoupon.serializer())
                if (!sigue(sello)) return Result.failure(IllegalStateException("Cambió la sesión"))
                if (llegoTarde(ArticleSection.COUPONS, turno)) return LECTURA_VIEJA
                _coupons.value = list
                leida(ArticleSection.COUPONS)
                Log.d(TAG, "✅ Loaded ${list.size} coupons")
                Result.success(Unit)
            } else {
                // Fallo tipado, datos previos INTACTOS; error visible sólo sin datos (spec §4.1/§6).
                Log.e(TAG, "❌ fetchCoupons error: HTTP $code")
                if (!negadaAlPuesto(ArticleSection.COUPONS, code, body, sello, turno) { _coupons.value = emptyList() }) {
                    sinCargar(ArticleSection.COUPONS, sello, _coupons.value.isEmpty())
                }
                Result.failure(Exception("Coupons HTTP $code"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ fetchCoupons exception: ${e.message}", e)
            sinCargar(ArticleSection.COUPONS, sello, _coupons.value.isEmpty(), e)
            Result.failure(e)
        } finally {
            if (sigue(sello)) _isLoading.value = false
        }
    }

    suspend fun createCoupon(payload: String): Boolean {
        val url = baseUrl() ?: return false
        return try {
            val body = payload.toRequestBody(JSON_MEDIA)
            val request = Request.Builder()
                .url("$url/coupons")
                .post(body)
                .build()

            val (code, responseBody) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Coupon created")
                releer(ArticleSection.COUPONS) { fetchCoupons() }
                true
            } else {
                Log.e(TAG, "❌ createCoupon error: HTTP $code")
                _errorMessage.value = motivoDelRechazo(code, responseBody, "Error al crear cupón", NO_SABEMOS_SI_SE_CREO)
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ createCoupon exception: ${e.message}", e)
            _errorMessage.value = motivoDelFallo(e, "Error al crear cupón", NO_SABEMOS_SI_SE_CREO)
            false
        }
    }

    suspend fun updateCoupon(couponId: String, payload: String): Boolean {
        val url = baseUrl() ?: return false
        return try {
            val body = payload.toRequestBody(JSON_MEDIA)
            val request = Request.Builder()
                .url("$url/coupons/$couponId")
                .put(body)
                .build()

            val (code, responseBody) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Coupon $couponId updated")
                releer(ArticleSection.COUPONS) { fetchCoupons() }
                true
            } else {
                Log.e(TAG, "❌ updateCoupon error: HTTP $code")
                _errorMessage.value = motivoDelRechazo(code, responseBody, "Error al actualizar cupón", NO_SABEMOS_SI_SE_GUARDO)
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ updateCoupon exception: ${e.message}", e)
            _errorMessage.value = motivoDelFallo(e, "Error al actualizar cupón", NO_SABEMOS_SI_SE_GUARDO)
            false
        }
    }

    suspend fun deleteCoupon(couponId: String): Boolean {
        val url = baseUrl() ?: return false
        return try {
            val request = Request.Builder()
                .url("$url/coupons/$couponId")
                .delete()
                .build()

            val (code, _) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Coupon $couponId deleted")
                releer(ArticleSection.COUPONS) { fetchCoupons() }
                true
            } else {
                Log.e(TAG, "❌ deleteCoupon error: HTTP $code")
                _errorMessage.value = "Error al eliminar cupón"
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ deleteCoupon exception: ${e.message}", e)
            _errorMessage.value = "Error al eliminar cupón"
            false
        }
    }

    // MARK: - Credit Packs

    /**
     * @param background la lista de membresías se precarga sola al pintar la
     * cuadrícula de productos: nadie la pidió y es opcional (no todos los venues
     * las usan). Su 403 no puede interrumpir una venta en curso. Desde D7 también es de fondo por omisión: en «Artículos»
     * toda lectura de una lista lo es, y la sección dice si el servidor la negó.
     */
    suspend fun fetchCreditPacks(background: Boolean = true): Result<Unit> {
        val sello = selloDeEstaCarga()
        val url = creditPackBaseUrl() ?: return Result.failure(IllegalStateException("Sin sucursal activa"))
        // Refresh de fondo silencioso: sin skeleton encima de datos buenos (spec refresco §6).
        val turno = empiezaLectura(ArticleSection.CREDIT_PACKS, _creditPacks.value.isEmpty())

        return try {
            val request = Request.Builder()
                .url("$url/credit-packs")
                .markBackground(background)
                .get()
                .build()

            val (code, body) = executeRequest(request)
            if (code in 200..299 && body.isNotEmpty()) {
                val list = decodeListEnvelope(body, CreditPack.serializer())
                if (!sigue(sello)) return Result.failure(IllegalStateException("Cambió la sesión"))
                if (llegoTarde(ArticleSection.CREDIT_PACKS, turno)) return LECTURA_VIEJA
                _creditPacks.value = list
                leida(ArticleSection.CREDIT_PACKS)
                Log.d(TAG, "✅ Loaded ${list.size} credit packs")
                Result.success(Unit)
            } else {
                // Fallo tipado, datos previos INTACTOS; error visible sólo sin datos (spec §4.1/§6).
                Log.e(TAG, "❌ fetchCreditPacks error: HTTP $code")
                if (!negadaAlPuesto(ArticleSection.CREDIT_PACKS, code, body, sello, turno) { _creditPacks.value = emptyList() }) {
                    sinCargar(ArticleSection.CREDIT_PACKS, sello, _creditPacks.value.isEmpty())
                }
                Result.failure(Exception("CreditPacks HTTP $code"))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e   // la releva una lectura más nueva: no es un fallo
        } catch (e: Exception) {
            Log.e(TAG, "❌ fetchCreditPacks exception: ${e.message}", e)
            sinCargar(ArticleSection.CREDIT_PACKS, sello, _creditPacks.value.isEmpty(), e)
            Result.failure(e)
        } finally {
            if (sigue(sello)) _isLoading.value = false
        }
    }

    suspend fun createCreditPack(payload: String): Boolean {
        val url = creditPackBaseUrl() ?: return false
        return try {
            val body = payload.toRequestBody(JSON_MEDIA)
            val request = Request.Builder()
                .url("$url/credit-packs")
                .post(body)
                .build()

            val (code, responseBody) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Credit pack created")
                releer(ArticleSection.CREDIT_PACKS) { fetchCreditPacks() }
                true
            } else {
                Log.e(TAG, "❌ createCreditPack error: HTTP $code")
                _errorMessage.value = motivoDelRechazo(code, responseBody, "Error al crear paquete de crédito", NO_SABEMOS_SI_SE_CREO)
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ createCreditPack exception: ${e.message}", e)
            _errorMessage.value = motivoDelFallo(e, "Error al crear paquete de crédito", NO_SABEMOS_SI_SE_CREO)
            false
        }
    }

    suspend fun updateCreditPack(packId: String, payload: String): Boolean {
        val url = creditPackBaseUrl() ?: return false
        return try {
            val body = payload.toRequestBody(JSON_MEDIA)
            val request = Request.Builder()
                .url("$url/credit-packs/$packId")
                .patch(body)
                .build()

            val (code, responseBody) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Credit pack $packId updated")
                releer(ArticleSection.CREDIT_PACKS) { fetchCreditPacks() }
                true
            } else {
                Log.e(TAG, "❌ updateCreditPack error: HTTP $code")
                _errorMessage.value = motivoDelRechazo(code, responseBody, "Error al actualizar paquete de crédito", NO_SABEMOS_SI_SE_GUARDO)
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ updateCreditPack exception: ${e.message}", e)
            _errorMessage.value = motivoDelFallo(e, "Error al actualizar paquete de crédito", NO_SABEMOS_SI_SE_GUARDO)
            false
        }
    }

    suspend fun deleteCreditPack(packId: String): Boolean {
        val url = creditPackBaseUrl() ?: return false
        return try {
            val request = Request.Builder()
                .url("$url/credit-packs/$packId")
                .delete()
                .build()

            val (code, _) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Credit pack $packId deleted")
                releer(ArticleSection.CREDIT_PACKS) { fetchCreditPacks() }
                true
            } else {
                Log.e(TAG, "❌ deleteCreditPack error: HTTP $code")
                _errorMessage.value = "Error al eliminar paquete de crédito"
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ deleteCreditPack exception: ${e.message}", e)
            _errorMessage.value = "Error al eliminar paquete de crédito"
            false
        }
    }

    // MARK: - Customer credit balance / sell in person / redeem (mobile routes)

    /** A customer's active, non-expired credit balances. */
    /** null = fetch FAILED (network/HTTP) — distinct from "customer has no
     *  credits". Collapsing both into emptyList made a fetch failure look like
     *  no membership, risking a re-charge. */
    /**
     * @param background la consulta corre SOLA al adjuntar un cliente al
     * carrito: el cajero pidió adjuntar al cliente, no ver sus créditos. La
     * tarjeta del carrito ya cuenta el fallo en línea ("No se pudieron cargar
     * los créditos… Toca para reintentar"), así que el modal global sólo
     * duplicaría el aviso encima de la pantalla de cobro.
     */
    suspend fun fetchCustomerCredits(
        customerId: String,
        background: Boolean = false,
    ): SaldoDelCliente? {
        val url = baseUrl() ?: return null
        return try {
            val request = Request.Builder()
                .url("$url/customers/$customerId/credit-balance")
                .markBackground(background)
                .get()
                .build()
            val (code, body) = executeRequest(request)
            if (code in 200..299 && body.isNotEmpty()) {
                saldoDeRespuesta(body)
            } else {
                Log.e(TAG, "❌ fetchCustomerCredits error: HTTP $code")
                null
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Codex r4 #2: la carga cancelada (se abrió otra clienta o «Vender») no es «sin respuesta» y no debe escribir nada.
            throw e
        } catch (e: Exception) {
            // Codex r5 #2: OkHttp sigue corriendo tras cancelar; si después falla la red, la carga sigue siendo cancelada.
            currentCoroutineContext().ensureActive()
            Log.e(TAG, "❌ fetchCustomerCredits exception: ${e.message}", e)
            null
        }
    }

    /**
     * Sell a pack to a customer in person (paid through the POS, not Stripe).
     *
     * @param background la entrega la dispara la cola durable (`PendingGrantQueue`) o el post-cobro, no un toque.
     * @param deliveryKey la llave de la entrega: una misma llave nunca crea dos compras (D4).
     * @param saleProof la foto firmada de lo vendido, tal como la mandó el servidor en la lista.
     * @param cobradoEnOrden se cobró en una orden del carrito, cuyo cobro ya sumó al «Total gastado» del cliente: el servidor no lo
     *   vuelve a sumar (D17). La ficha cobra a mano, sin orden: false.
     * @param soldByStaffId quién vendió, si se sabe: la sesión de ahora puede ser de otra persona (hz:1f4cd856:D1).
     * @return lo que contestó el servidor, sin decidir nada: lo clasifica la cola.
     */
    suspend fun sellPackToCustomer(
        packId: String,
        customerId: String,
        background: Boolean = false,
        deliveryKey: String? = null,
        saleProof: String? = null,
        cobradoEnOrden: Boolean = false,
        soldByStaffId: String? = null,
    ): RespuestaDeEntrega {
        val url = baseUrl() ?: return RespuestaDeEntrega(null, null)
        return try {
            val payload = kotlinx.serialization.json.buildJsonObject {
                put("customerId", kotlinx.serialization.json.JsonPrimitive(customerId))
                deliveryKey?.let { put("deliveryKey", kotlinx.serialization.json.JsonPrimitive(it)) }
                saleProof?.let { put("saleProof", kotlinx.serialization.json.JsonPrimitive(it)) }
                if (cobradoEnOrden) put("cobradoEnOrden", kotlinx.serialization.json.JsonPrimitive(true))
                soldByStaffId?.let { put("soldByStaffId", kotlinx.serialization.json.JsonPrimitive(it)) }
            }.toString()
            val request = Request.Builder()
                .url("$url/credit-packs/$packId/sell")
                .tag(com.avoqado.pos.core.data.network.ColaConReloj::class.java, com.avoqado.pos.core.data.network.ColaConReloj)
                .conSello(com.avoqado.pos.core.data.network.selloDeLaPasadaEnCurso())
                .markBackground(background)
                .post(payload.toRequestBody(JSON_MEDIA))
                .build()
            val (code, body) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Pack $packId sold to $customerId")
                RespuestaDeEntrega(code, null)
            } else {
                Log.e(TAG, "❌ sellPackToCustomer error: HTTP $code")
                RespuestaDeEntrega(code, mensajeDelServidor(body))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "❌ sellPackToCustomer exception: ${e.message}", e)
            RespuestaDeEntrega(null, null)
        }
    }

    /**
     * Lo que dice la hoja si el guardado no llegó a tener respuesta. Sin red se dice como tal, y nunca se enseña el texto técnico de la excepción.
     * hz:212e7ce1:D2: si se cortó o se agotó el tiempo ya con la petición afuera, pudo quedar guardado: se dice [siNoSabemos], nunca que falló.
     */
    private fun motivoDelFallo(e: Exception, respaldo: String, siNoSabemos: String? = null): String = when {
        siNoSabemos != null && e is IOException && e !is SesionCambiada && e !is SesionSinRenovar && !nuncaSalio(e) -> siNoSabemos
        ServerErrorText.isOffline(e) -> ServerErrorText.humanize(e, respaldo)
        else -> respaldo
    }

    /** Un 408 o un 5xx, con mensaje o sin él, no dice que no se guardó: pudo fallar después de guardar o perder la respuesta (Codex r1 #3 y r3 #4). */
    private fun motivoDelRechazo(code: Int, body: String, respaldo: String, siNoSabemos: String): String =
        if (code == 408 || code >= 500) siNoSabemos else ServerErrorText.fromResponseBody(body, respaldo)

    private fun mensajeDelServidor(body: String): String? = runCatching {
        (json.parseToJsonElement(body) as? kotlinx.serialization.json.JsonObject)?.get("message")
            ?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            ?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /**
     * ¿El servidor tiene un cobro en efectivo con esa llave? Es evidencia, no un cobro: `null` = no se pudo saber (sin red, 403, 5xx,
     * algo que no es nuestra API); `false` = contestó y no lo tiene. `by-key` sólo reconoce efectivo puro.
     */
    suspend fun cobroEnEfectivoPorLlave(venueId: String, llave: String): Boolean? = try {
        val request = Request.Builder()
            .url("${ApiConstants.BASE_URL}/mobile/venues/$venueId/payments/by-key/$llave")
            .markBackground(true)
            .get()
            .build()
        val (code, body) = executeRequest(request)
        if (code !in 200..299) {
            null
        } else {
            val raiz = json.parseToJsonElement(body) as? kotlinx.serialization.json.JsonObject
            val exito = (raiz?.get("success") as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { !it.isString }?.content == "true"
            if (!exito || raiz == null || "data" !in raiz) null else raiz["data"] !is kotlinx.serialization.json.JsonNull
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "No se pudo consultar el cobro por llave: ${e.message}")
        null
    }

    /**
     * hz:16b4e757:D3: la llave dura lo que la ventana «Canjear crédito», aunque se quede abierta toda la noche: tocar otra vez en ella repite el
     * mismo canje, nunca hace otro.
     */
    internal var canje = canjeDeUnaVentana()
        private set

    private fun canjeDeUnaVentana() = EnvioConLlave(client, vigenciaNanos = Long.MAX_VALUE)

    /** Otra ventana es otro canje. Lo que quedó sin confirmar no se recuerda: si ya se descontó, el SERVIDOR pregunta «¿Es otro?». */
    fun abrirCanje() {
        canje = canjeDeUnaVentana()
    }

    /**
     * Canjear un crédito de un saldo. [visto]: el último movimiento que la ventana ya enseñó («Sí, canjear otro»), o null. Online-only a
     * propósito.
     */
    suspend fun redeemCredit(balanceId: String, visto: String?): ResultadoDeCanje {
        val url = baseUrl() ?: return ResultadoDeCanje.Error("Sin negocio activo")
        // Todo sale sólo con la sesión de quien tocó «Canjear», también la repetición.
        val sello = secureStorage.generacion
        val cuerpo = JsonObject(mapOf("lastSeenTransactionId" to JsonPrimitive(visto))).toString()
        return try {
            when (val r = canje.post("$url/credit-balances/$balanceId/redeem", cuerpo, confirma = ::esCanje) { conSello(sello) }) {
                EnvioConLlave.Desenlace.SinConfirmar -> ResultadoDeCanje.SinConfirmar
                is EnvioConLlave.Desenlace.NuncaSalio -> ResultadoDeCanje.SinRed
                is EnvioConLlave.Desenlace.Respondio -> {
                    val motivo = ServerErrorText.fromResponseBody(r.cuerpo, "No se pudo canjear el crédito")
                    if (r.codigo in 200..299) ResultadoDeCanje.Hecho
                    else ultimoDescontado(r.cuerpo)?.let { ResultadoDeCanje.Repetido(motivo, it) } ?: ResultadoDeCanje.Error(motivo)
                }
            }
        } catch (e: SesionCambiada) {
            ResultadoDeCanje.SinConfirmar // entró otra persona a media petición
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "❌ redeemCredit: ${e.message}", e)
            ResultadoDeCanje.SinConfirmar // no se sabe hasta dónde llegó
        }
    }

    /** El 2xx de NUESTRA ruta trae el movimiento; uno cortado o ajeno (la página de un WiFi con portal) no es un «sí». */
    private fun esCanje(cuerpo: String): Boolean = runCatching {
        !json.parseToJsonElement(cuerpo).jsonObject.getValue("transaction").jsonObject["id"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()
    }.getOrDefault(false)

    /** Sólo el «¿Es otro?» del SERVIDOR (409 `CREDIT_LOOKS_REPEATED`) lo trae. */
    private fun ultimoDescontado(cuerpo: String): String? = runCatching {
        json.parseToJsonElement(cuerpo).jsonObject.getValue("details").jsonObject["lastTransactionId"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()

    // MARK: - Product Options

    suspend fun fetchProductOptions(): Result<Unit> {
        val sello = selloDeEstaCarga()
        val venueId = secureStorage.venueId ?: return Result.failure(IllegalStateException("Sin sucursal activa"))
        val url = "${ApiConstants.BASE_URL}/mobile/venues/$venueId/product-options"
        empiezaLectura(ArticleSection.OPTIONS, _productOptions.value.isEmpty())

        return try {
            val request = Request.Builder()
                .url(url)
                .get()
                .build()

            val (code, body) = executeRequest(request)
            if (code in 200..299 && body.isNotEmpty()) {
                val wrapper = json.decodeFromString<ProductOptionsListResponse>(body)
                val list = wrapper.data
                if (!sigue(sello)) return Result.failure(IllegalStateException("Cambió la sesión"))
                _productOptions.value = list
                leida(ArticleSection.OPTIONS)
                Log.d(TAG, "✅ Loaded ${list.size} product options")
                Result.success(Unit)
            } else {
                Log.e(TAG, "❌ fetchProductOptions error: HTTP $code")
                sinCargar(ArticleSection.OPTIONS, sello, _productOptions.value.isEmpty())
                Result.failure(Exception("ProductOptions HTTP $code"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ fetchProductOptions exception: ${e.message}", e)
            sinCargar(ArticleSection.OPTIONS, sello, _productOptions.value.isEmpty(), e)
            Result.failure(e)
        } finally {
            if (sigue(sello)) _isLoading.value = false
        }
    }

    suspend fun createProductOption(payload: String): Boolean {
        val venueId = secureStorage.venueId ?: return false
        val url = "${ApiConstants.BASE_URL}/mobile/venues/$venueId/product-options"
        return try {
            val body = payload.toRequestBody(JSON_MEDIA)
            val request = Request.Builder()
                .url(url)
                .post(body)
                .build()

            val (code, responseBody) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Product option created")
                fetchProductOptions()
                true
            } else {
                Log.e(TAG, "❌ createProductOption error: HTTP $code")
                _errorMessage.value = motivoDelRechazo(code, responseBody, "Error al crear opción de producto", NO_SABEMOS_SI_SE_CREO)
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ createProductOption exception: ${e.message}", e)
            _errorMessage.value = motivoDelFallo(e, "Error al crear opción de producto", NO_SABEMOS_SI_SE_CREO)
            false
        }
    }

    suspend fun deleteProductOption(optionId: String): Boolean {
        val venueId = secureStorage.venueId ?: return false
        val url = "${ApiConstants.BASE_URL}/mobile/venues/$venueId/product-options/$optionId"
        return try {
            val request = Request.Builder()
                .url(url)
                .delete()
                .build()

            val (code, _) = executeRequest(request)
            if (code in 200..299) {
                Log.d(TAG, "✅ Product option $optionId deleted")
                fetchProductOptions()
                true
            } else {
                Log.e(TAG, "❌ deleteProductOption error: HTTP $code")
                _errorMessage.value = "Error al eliminar opción de producto"
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ deleteProductOption exception: ${e.message}", e)
            _errorMessage.value = "Error al eliminar opción de producto"
            false
        }
    }

    // MARK: - Insumos

    /**
     * Todos los insumos activos del negocio, por nombre: el mismo endpoint del conteo de inventario, que no filtra ni pagina (la
     * búsqueda la hace la app). Si falla, el `message` ya es lo que se le dice a la persona.
     */
    suspend fun fetchRawMaterials(): Result<List<RawMaterial>> {
        val respaldo = "No se pudieron cargar los insumos. Inténtalo de nuevo."
        val sello = selloDeEstaCarga()
        val url = baseUrl() ?: return Result.failure(IllegalStateException(respaldo))
        return try {
            val request = Request.Builder()
                .url("$url/inventory/raw-materials")
                .get()
                // En primer plano a propósito (Codex r1 de D7): la búsqueda la inicia la persona y, sin `inventory:read`, el
                // 403 puede abrir el PIN de un gerente que la autorice.
                .build()

            val (code, body) = executeRequest(request)
            when {
                !sigue(sello) -> Result.failure(IllegalStateException(respaldo))
                code in 200..299 -> Result.success(json.decodeFromString(InsumosDelNegocio.serializer(), body).rawMaterials)
                else -> {
                    Log.e(TAG, "❌ fetchRawMaterials error: HTTP $code")
                    Result.failure(IllegalStateException(ServerErrorText.fromResponseBody(body, respaldo)))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "❌ fetchRawMaterials exception: ${e.message}", e)
            Result.failure(IllegalStateException(motivoDelFallo(e, respaldo), e))
        }
    }
}

/** Sin valor por defecto a propósito: una respuesta sin la lista es un fallo, no «no hay insumos». */
@Serializable
private data class InsumosDelNegocio(val rawMaterials: List<RawMaterial>)

/** El producto del catálogo guardado, en la forma de Artículos (sólo lectura, IVA por producto plan 7). */
internal fun Product.aArticuloDeLectura() = ArticleProduct(
    id = id, name = name, description = description, type = type, sku = sku, gtin = gtin, price = priceValue,
    active = active, trackInventory = trackInventory, inventoryMethod = inventoryMethod, unit = unit,
    categoryId = categoryId, category = category?.let { ArticleCategory(id = it.id, name = it.name, color = it.color) },
    durationMinutes = duration, ivaTratamiento = ivaTratamiento,
    desdeCatalogoGuardado = true, // r2 R2-14: la ficha que se abra de aquí es de sólo lectura
)

internal const val AVISO_FICHA_SIN_CONEXION =
    "Esta ficha se abrió sin conexión: ciérrala y vuelve a abrirla con conexión para editarla."

internal const val AVISO_CATALOGO_GUARDADO =
    "Sin conexión: estás viendo el catálogo guardado. Para crear o editar productos necesitas conexión."
