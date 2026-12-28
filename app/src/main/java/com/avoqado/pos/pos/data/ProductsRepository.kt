package com.avoqado.pos.pos.data

import com.avoqado.pos.core.data.network.EnvioConLlave
import kotlin.coroutines.cancellation.CancellationException
import android.util.Log
import com.avoqado.pos.cashdrawer.data.InstanteMonotonico
import com.avoqado.pos.cashdrawer.data.instanteMonotonicoAhora
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.RespuestaProhibida
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.data.network.conSello
import com.avoqado.pos.customers.domain.sinAcentos
import com.avoqado.pos.pos.data.model.AutomaticosGuardados
import com.avoqado.pos.pos.data.model.CategoriesResponse
import com.avoqado.pos.pos.data.model.CreateProductRequest
import com.avoqado.pos.pos.data.model.CreateProductResponse
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.data.model.ProductsResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

/** hz:310453f8:D14: el alta se mandó y no sabemos si quedó. Nunca es «falló»: repetirla igual no crea otra. */
data object ProductoSinConfirmar : Exception(
    "No se pudo confirmar si el producto se guardó. Inténtalo otra vez con los mismos datos: no se duplica.",
)

@Singleton
class ProductsRepository @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
    private val payloadCache: com.avoqado.pos.core.data.local.PayloadCache,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val envio = EnvioConLlave(client)

    private val _products = MutableStateFlow<List<Product>>(emptyList())
    val products: StateFlow<List<Product>> = _products.asStateFlow()

    private val _categories = MutableStateFlow<List<ProductCategory>>(emptyList())
    val categories: StateFlow<List<ProductCategory>> = _categories.asStateFlow()

    private val _automaticos = MutableStateFlow<AutomaticosGuardados?>(null)

    /** hz:3d4be3d8:D3: los descuentos que la caja pone sola en su `venueId`, con la hora del SERVIDOR. null = todavía no se saben. */
    val automaticos: StateFlow<AutomaticosGuardados?> = _automaticos.asStateFlow()

    /** Seams de prueba: el reloj monótono con su arranque, y la hora de pared. */
    internal var instante: () -> InstanteMonotonico = ::instanteMonotonicoAhora
    internal var horaDePared: () -> Long = System::currentTimeMillis

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /**
     * hz:5fad4f26:D7 (Codex r1): la última carga la negó el SERVIDOR por `menu:read` (su 403 trae `required`). Lo lee «Imprimir
     * etiqueta», que pide el catálogo de fondo y dice por qué no hay artículos. Una carga buena u otro error lo apagan.
     */
    private val _menuNegado = MutableStateFlow(false)
    val menuNegado: StateFlow<Boolean> = _menuNegado.asStateFlow()

    /** De quién es ese «no»: la sesión ([SecureStorage.generacion]) y la sucursal. Otra persona u otro negocio no lo heredan (Codex r2). */
    @Volatile
    private var duenoDelNo: Pair<Long, String>? = null

    /**
     * Publica el «no» (o lo borra) sólo si sigue adentro quien PIDIÓ la carga: [sesion] y [venue] se capturan al empezar la
     * petición. Una respuesta vieja que llega después de un cambio de usuario por PIN no se le queda al que entró (Codex r3).
     * Mirar y publicar van bajo el MISMO candado que el cambio de sesión ([SecureStorage.siSigueLaGeneracion]): un relevo no se
     * cuela entre los dos (Codex r4).
     */
    /**
     * Las cargas visibles que encendieron «cargando» y no han terminado, con la sesión que las pidió (D7 Codex r5; D16). Entre
     * las de la sesión de quien está adentro, la ÚLTIMA en terminar decide: apaga el indicador y deja su error (o ninguno). Así
     * un refresco de fondo que contestó 503 antes no le apaga «Cargando productos…» ni le deja error a Cobrar, que sigue en
     * camino. Una carga de quien ya salió por PIN no cuenta para eso (no le esconde su error a quien entró, Codex r2); sólo
     * apaga el indicador si ya no carga nadie, para que no se quede prendido.
     */
    private val cargasVisibles = java.util.concurrent.atomic.AtomicLong(0)
    private val cargasEnCurso = mutableMapOf<Long, Long>() // id de la carga → sesión que la pidió

    /**
     * D16: [cargasEnCurso], «cargando» y el error de una carga se mueven juntos bajo este candado. Una carga se registra bajo el
     * candado de la sesión ([SecureStorage.siSigueLaGeneracion]) y luego éste: una que sale de leer el disco después de un
     * relevo por PIN ya no se registra (prendía «Cargando productos…» a quien entró, o se lo apagaba a media carga). Orden fijo:
     * el de la sesión y luego éste, nunca al revés (dentro de éste no se llama a [SecureStorage]).
     */
    private val candadoDeCarga = Any()

    private fun marcarMenuNegado(negado: Boolean, venue: String, sesion: Long) {
        if (!negado && !_menuNegado.value && duenoDelNo == null) return // nada que publicar ni que borrar
        secureStorage.siSigueLaGeneracion(sesion) {
            if (sigueSiendo(venue)) {
                duenoDelNo = if (negado) sesion to venue else null
                _menuNegado.value = negado
            }
        }
    }

    /**
     * D16: una carga visible terminó y sale de [cargasEnCurso].
     * - Si sigue adentro quien la pidió (mirado bajo el candado del relevo, para que no se cuele uno entre mirar y publicar) y
     *   es la última de SU sesión en curso: apaga «cargando» y publica su [error] (o ninguno).
     * - Si ya entró otra persona: sólo apaga «cargando» si ya no hay NINGUNA carga en curso; nunca toca el error.
     * Una carga de la sucursal anterior (o de antes de [clearCache]) no toca nada: la del negocio nuevo es la dueña del
     * indicador.
     */
    private fun terminarCarga(miCarga: Long, venue: String, sesion: Long, error: String?) {
        val deEstaSesion = secureStorage.siSigueLaGeneracion(sesion) {
            val mismaSucursal = sigueSiendo(venue)
            synchronized(candadoDeCarga) {
                val estaba = cargasEnCurso.remove(miCarga) != null
                if (estaba && mismaSucursal && cargasEnCurso.values.none { it == sesion }) {
                    _error.value = error
                    _isLoading.value = false
                }
            }
        }
        if (!deEstaSesion) {
            val mismaSucursal = sigueSiendo(venue)
            synchronized(candadoDeCarga) {
                val estaba = cargasEnCurso.remove(miCarga) != null
                if (estaba && mismaSucursal && cargasEnCurso.isEmpty()) _isLoading.value = false
            }
        }
    }

    /**
     * La lista es la del negocio ACTUAL. `switchVenue` guarda el negocio nuevo antes de limpiar y volver
     * a pedir, así que una lectura o respuesta del negocio anterior que llega tarde se descarta: si no,
     * Cobrar (y el aviso de merma) mostrarían productos de otro negocio. Espejo de iOS.
     */
    private fun sigueSiendo(venue: String) = secureStorage.venueId == venue

    /**
     * Offline-first (Corte A): hidrata productos/categorías desde el espejo en
     * disco. Instantáneo y sin red — el fetch de red lo refresca después. Solo
     * pisa el estado si está vacío (nunca degrada datos frescos a cache viejo).
     */
    /** hz:fa9f0001:D3: el cambio de sucursal pinta el catálogo guardado antes de ir a la red (la red va por detrás). */
    suspend fun hidratarDelDisco(venue: String) = hydrateFromCache(venue)

    private suspend fun hydrateFromCache(venue: String) {
        // Antes que los productos: ninguno se puede agregar sin que la caja ya sepa su descuento.
        hidratarAutomaticos(venue)
        if (_products.value.isNotEmpty()) return
        val cached = payloadCache.load(com.avoqado.pos.core.data.local.PayloadCache.TYPE_PRODUCTS, venue) ?: return
        runCatching {
            val products = json.decodeFromString<List<Product>>(cached.json)
            if (products.isNotEmpty() && _products.value.isEmpty() && sigueSiendo(venue)) {
                _products.value = products
                _categories.value = products
                    .mapNotNull { it.category }
                    .distinctBy { it.id }
                    .sortedBy { it.sortOrder ?: 0 }
                Log.d("📦", "🗂️ Catálogo hidratado del cache: ${products.size} productos (hace ${cached.ageMinutes} min)")
            }
        }.onFailure { Log.e("📦", "❌ Cache de productos corrupto: ${it.message}") }
    }

    private suspend fun hidratarAutomaticos(venue: String) {
        // Entrar por correo en otra sucursal no pasa por [clearCache] (D16): las de la anterior se van aquí.
        if (sigueSiendo(venue)) _automaticos.update { a -> a?.takeIf { it.venueId == venue } }
        if (_automaticos.value != null) return
        val cached = payloadCache.load(com.avoqado.pos.core.data.local.PayloadCache.TYPE_AUTOMATICOS, venue) ?: return
        runCatching {
            val guardados = json.decodeFromString<AutomaticosGuardados>(cached.json)
            if (guardados.venueId != venue) return
            // Lo que bajó mientras se leía el disco es más nuevo: no se pisa.
            _automaticos.update { a -> if (a?.venueId == venue || !sigueSiendo(venue)) a else guardados }
        }.onFailure { Log.e("📦", "❌ Descuentos automáticos guardados ilegibles: ${it.message}") }
    }

    /**
     * Las reglas de [result] con sus relojes. `null` = no vinieron (un SERVIDOR anterior) y se queda lo que había; una lista vacía sí se
     * publica y se guarda: borra las de antes. La pareja de `catalogAt` es el instante en que SALIÓ la petición ([salio]): con el de
     * llegada, una respuesta lenta atrasaría la hora. Lo que tardó nunca pasa de lo que corrió el monótono desde [antes]: si alguien mueve
     * la hora del aparato con la petición en camino, el error es de segundos y no de horas.
     */
    private fun automaticosDe(venue: String, result: ProductsResponse, salio: Long, antes: InstanteMonotonico): AutomaticosGuardados? {
        val reglas = result.automaticos ?: return null
        val catalogAt = result.catalogAt ?: return null
        val ahora = instante()
        val pared = horaDePared()
        val tardo = (pared - salio).coerceIn(0, (ahora.ms - antes.ms).coerceAtLeast(0))
        return AutomaticosGuardados(venue, reglas, catalogAt, ahora.arranque, ahora.ms - tardo, pared - tardo)
    }

    /**
     * @param enSegundoPlano el refresco automático de [RefrescoDelCatalogo]: no es una carga que el usuario pidió, así que
     * con la lista ya pintada NO toca `isLoading` (el botón «Actualizar» del Cobrar giraría solo cada 5 min) ni `error`, y
     * un fallo se queda en el log; el catálogo del caché sigue ahí. Con la lista VACÍA es lo único que hay en pantalla y
     * se ve como la carga normal («Cargando productos…», no «No hay productos»). La petición lleva
     * [ForbiddenInterceptor.BACKGROUND_HEADER]: este endpoint pide `menu:read` y un 403 de fondo no debe abrir el modal de
     * permisos ni el teclado del PIN de gerente encima de la venta. La carga que el usuario pide (el valor por omisión)
     * queda como siempre. Sin negocio activo o sin sesión no hace nada (los dos `return`).
     */
    suspend fun fetchProducts(venueId: String? = null, enSegundoPlano: Boolean = false) {
        val venue = venueId ?: secureStorage.venueId ?: return
        // D7 (Codex r2 y r3): la sesión de quien pide esta carga; el «no» del menú de otra sesión o sucursal no se hereda
        // mientras viaja.
        val sesion = secureStorage.generacion
        duenoDelNo?.let { if (it != (sesion to venue)) marcarMenuNegado(false, venue, sesion) }
        // Cache primero: la UI pinta al instante aunque no haya red.
        hydrateFromCache(venue)
        // Se cambió de negocio mientras se leía el disco: la petición del negocio nuevo ya va en camino
        // y es la dueña del indicador y del error; ésta no los toca.
        if (!sigueSiendo(venue)) return
        // ¿Lo ve el cajero? La carga que él pidió, siempre; la de fondo, sólo si no hay nada más que mostrar.
        // D16: sólo si sigue adentro quien la pidió, mirado bajo el candado del relevo. Si no, esta carga ya no es de nadie en
        // pantalla: no prende ni apaga «cargando» ni deja error (miCarga = 0).
        var miCarga = 0L
        if (!enSegundoPlano || _products.value.isEmpty()) {
            secureStorage.siSigueLaGeneracion(sesion) {
                if (sigueSiendo(venue)) {
                    synchronized(candadoDeCarga) {
                        miCarga = cargasVisibles.incrementAndGet()
                        cargasEnCurso[miCarga] = sesion
                        _isLoading.value = true
                        _error.value = null
                    }
                }
            }
        }
        val visible = miCarga != 0L
        // D7 (Codex r5) y D16: el error de esta carga lo publica [terminarCarga] al final, sólo si es la última en terminar y
        // sigue adentro quien la pidió; una carga de la sesión anterior no le deja su error a quien entró.
        var miError: String? = null
        Log.d("📦", "Fetching products for venue: $venue")

        try {
            val token = secureStorage.accessToken ?: return
            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/venues/$venue/products")
                .header("Authorization", "Bearer $token")
                .apply { if (enSegundoPlano) header(ForbiddenInterceptor.BACKGROUND_HEADER, "1") }
                // D7 (Codex r4): la de fondo sale con el sello de quien la pidió; si mientras tanto entró otra persona por PIN,
                // no sale con su sesión (`AuthInterceptor`). La que pide el cajero en Cobrar queda como siempre.
                .apply { if (enSegundoPlano) conSello(sesion) }
                .build()

            val antes = instante()
            // El cuerpo también se baja aquí: leído después, la pantalla se congelaba mientras llegaba (hz:c4dc4b15:D3, Codex r5).
            val (response, body) = withContext(Dispatchers.IO) {
                client.newCall(request).execute().use { it to if (it.isSuccessful || it.code == 403) it.body?.string().orEmpty() else "" }
            }
            if (response.isSuccessful) {
                val result = json.decodeFromString<ProductsResponse>(body)
                val bajaron = automaticosDe(venue, result, response.sentRequestAtMillis, antes)
                // Cada producto lleva la hora del catálogo con que se mostró su precio (también en el caché).
                val activeProducts = result.data.filter { it.active != false }.map { it.copy(catalogAt = result.catalogAt) }
                val cats = activeProducts
                    .mapNotNull { it.category }
                    .distinctBy { it.id }
                    .sortedBy { it.sortOrder ?: 0 }
                // hz:fa9f0001:D3 (Codex r3 #5): sólo si sigue la misma sesión en la misma sucursal (Centro → Norte → Centro: la carga del
                // regreso es la dueña; ésta trae el catálogo de antes). Se mira justo antes de publicar; un cambio en ese instante queda en
                // huecos-extremadamente-raros.md (Codex r4 #5) y lo corrige la carga del cambio.
                if (!sigueSiendo(venue) || secureStorage.generacion != sesion) {
                    Log.w("📦", "⏭️ Respuesta de productos de otro negocio o de otra sesión ($venue) descartada")
                    return
                }
                if (bajaron != null) _automaticos.value = bajaron
                _products.value = activeProducts
                _categories.value = cats
                marcarMenuNegado(false, venue, sesion)

                // Espejo en disco: el próximo arranque sin red carga esto.
                payloadCache.save(
                    com.avoqado.pos.core.data.local.PayloadCache.TYPE_PRODUCTS,
                    venue,
                    json.encodeToString(
                        kotlinx.serialization.builtins.ListSerializer(Product.serializer()),
                        activeProducts,
                    ),
                )
                if (bajaron != null) {
                    payloadCache.save(
                        com.avoqado.pos.core.data.local.PayloadCache.TYPE_AUTOMATICOS,
                        venue,
                        json.encodeToString(AutomaticosGuardados.serializer(), bajaron),
                    )
                }

                Log.d("📦", "✅ Loaded ${activeProducts.size} products, ${cats.size} categories")
            } else if (sigueSiendo(venue)) {
                marcarMenuNegado(
                    response.code == 403 && RespuestaProhibida.esFaltaDePermiso(body, "menu:read"),
                    venue,
                    sesion,
                )
                miError = "Error al cargar productos (${response.code})"
                Log.e("📦", "❌ Products fetch failed: ${response.code}")
            }
        } catch (e: Exception) {
            // D7 (Codex r2): sin red no se sabe si el menú se niega; «Etiquetas de precio» no dice un «no» viejo.
            marcarMenuNegado(false, venue, sesion)
            // Sin red: si el cache ya hidrató, el catálogo sigue completo y NO
            // se muestra error de pantalla — solo queda el log.
            if (_products.value.isNotEmpty()) {
                Log.w("📦", "⚠️ Sin red, operando con catálogo cacheado (${_products.value.size} productos)")
            } else {
                miError = "Error de conexión al cargar productos"
            }
            Log.e("📦", "❌ Products fetch error: ${e.message}")
        } finally {
            if (visible) terminarCarga(miCarga, venue, sesion, miError)
        }
    }

    /**
     * Offline-first Corte E: una venta SIN red descuenta el stock local de los
     * productos con seguimiento — la aproximación "~X restantes" se mantiene
     * honesta entre syncs (el conteo EXACTO lo recalcula el server al
     * reconciliar; el próximo fetch pisa esta aproximación). También se
     * persiste al cache para que un reinicio offline no la pierda.
     */
    suspend fun applyLocalSale(items: List<Pair<String, Int>>) {
        if (items.isEmpty()) return
        val sold = items.groupBy({ it.first }, { it.second }).mapValues { (_, v) -> v.sum() }
        _products.value = _products.value.map { p ->
            val qty = sold[p.id] ?: return@map p
            if (p.trackInventory == true && p.availableQuantity != null) {
                p.copy(availableQuantity = p.availableQuantity - qty)
            } else {
                p
            }
        }
        secureStorage.venueId?.let { venue ->
            payloadCache.save(
                com.avoqado.pos.core.data.local.PayloadCache.TYPE_PRODUCTS,
                venue,
                json.encodeToString(
                    kotlinx.serialization.builtins.ListSerializer(Product.serializer()),
                    _products.value,
                ),
            )
        }
        Log.d("📦", "📴 Stock local descontado: ${sold.size} producto(s)")
    }

    fun getProduct(productId: String): Product? {
        return _products.value.find { it.id == productId }
    }

    fun getProductsByCategory(categoryId: String): List<Product> {
        return _products.value.filter { it.categoryId == categoryId }
    }

    fun searchProducts(query: String): List<Product> {
        // Sin acentos, como «Buscar» (hz:f240839f:D7); el código sólo ignora las mayúsculas.
        val q = sinAcentos(query)
        if (q.isBlank()) return _products.value
        val codigo = query.lowercase()
        return _products.value.filter {
            sinAcentos(it.name).contains(q) ||
                it.sku?.lowercase()?.contains(codigo) == true ||
                it.description?.let(::sinAcentos)?.contains(q) == true
        }
    }

    // MARK: - Fetch menu categories (GET /dashboard/venues/{id}/menucategories)

    suspend fun fetchMenuCategories(): CategoriasDelAlta {
        val venue = secureStorage.venueId ?: return CategoriasDelAlta.Fallo

        return try {
            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/venues/$venue/categories")
                // Es la lista de un selector opcional: su 403 (`menu:read`) no abre el aviso de permisos encima del alta.
                .header(ForbiddenInterceptor.BACKGROUND_HEADER, "1")
                .build()

            val (code, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(request).execute()
                response.code to (response.body?.string() ?: "")
            }

            if (code in 200..299) {
                // Backend may return either {"data": [...]} or a bare array [...]
                val categories = try {
                    val result = json.decodeFromString<CategoriesResponse>(body)
                    result.data
                } catch (_: Exception) {
                    json.decodeFromString<List<ProductCategory>>(body)
                }
                Log.d("📦", "Fetched ${categories.size} menu categories")
                CategoriasDelAlta.Lista(categories)
            } else if (code == 403 && RespuestaProhibida.esDenegacionPropia(body)) {
                Log.w("📦", "Menu categories: el puesto no puede leerlas (403)")
                CategoriasDelAlta.Negada
            } else {
                Log.e("📦", "Menu categories fetch failed: $code")
                CategoriasDelAlta.Fallo
            }
        } catch (e: Exception) {
            Log.e("📦", "Menu categories error: ${e.message}")
            CategoriasDelAlta.Fallo
        }
    }

    // MARK: - Create product (POST /dashboard/venues/{id}/products)

    suspend fun createProduct(request: CreateProductRequest): Result<Product> {
        val venue = secureStorage.venueId ?: return Result.failure(Exception("No venue selected"))

        return try {
            val cuerpo = json.encodeToString(CreateProductRequest.serializer(), request)
            // hz:310453f8:D14: con llave; si la respuesta se pierde, la repetición contesta lo que el SERVIDOR ya hizo.
            val desenlace = envio.post("${ApiConstants.BASE_URL}/mobile/venues/$venue/products", cuerpo, confirma = { productoCreado(it) != null }) {
                conSello(secureStorage.generacion)
            }
            when (desenlace) {
                EnvioConLlave.Desenlace.SinConfirmar -> Result.failure(ProductoSinConfirmar)
                is EnvioConLlave.Desenlace.NuncaSalio -> Result.failure(Exception("Sin conexión. Revisa la red e inténtalo de nuevo."))
                is EnvioConLlave.Desenlace.Respondio -> {
                    val (code, body) = desenlace.codigo to desenlace.cuerpo
                    val product = if (code in 200..299) productoCreado(body) else null
                    if (product != null) {
                        // Sólo si seguimos en el negocio donde se creó. Por id: una repetición contesta un producto que el
                        // refresco del catálogo ya pudo haber traído, y dos con el mismo id cierran la cuadrícula.
                        if (sigueSiendo(venue)) _products.value = _products.value.filterNot { it.id == product.id } + product
                        Log.d("📦", "Product created: ${product.name}")
                        Result.success(product)
                    } else {
                        Log.e("📦", "Create product failed: $code - $body")
                        // «Ya lo tiene…, búscalo»: que la lista lo traiga.
                        if (code == 409) fetchProducts(venue, enSegundoPlano = true)
                        Result.failure(Exception(ServerErrorText.fromResponseBody(body, "Error al crear producto ($code)")))
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("📦", "Create product error: ${e.message}")
            Result.failure(e)
        }
    }

    private fun productoCreado(body: String): Product? =
        runCatching { json.decodeFromString<CreateProductResponse>(body).data }.getOrNull()

    fun clearCache() {
        _products.value = emptyList()
        _categories.value = emptyList()
        _automaticos.value = null
        // Una petición del negocio anterior ya no apaga el indicador (ver `sigueSiendo`): se reinicia aquí.
        synchronized(candadoDeCarga) {
            cargasEnCurso.clear()
            _isLoading.value = false
            _error.value = null
        }
        // D7 (Codex r2): el «no» del menú era de la sucursal anterior.
        duenoDelNo = null
        _menuNegado.value = false
    }
}

/**
 * Lo que contestó la lista de categorías del alta rápida (hz:5fad4f26:D4, Codex r2): de esto depende si la hoja exige una.
 * Una lista vacía o negada deja dar de alta sin categoría (el SERVIDOR la pone en «sin categoría»); un fallo no, porque no se
 * sabe si el negocio tiene categorías y el alta caería en la que el servidor elija.
 */
sealed interface CategoriasDelAlta {
    data class Lista(val categorias: List<ProductCategory>) : CategoriasDelAlta
    /** NUESTRO servidor le niega la lista a este puesto (`menu:read`). */
    data object Negada : CategoriasDelAlta
    /** Sin red, un error del servidor o un 403 ajeno. */
    data object Fallo : CategoriasDelAlta
}

/** ¿Se puede guardar el alta sin elegir categoría? `null` = todavía no contesta. PURA. */
fun categoriaEsOpcional(respuesta: CategoriasDelAlta?): Boolean = when (respuesta) {
    is CategoriasDelAlta.Lista -> respuesta.categorias.isEmpty()
    CategoriasDelAlta.Negada -> true
    CategoriasDelAlta.Fallo, null -> false
}
