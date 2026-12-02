package com.avoqado.pos.pos.data

import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.ServerErrorText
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
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ProductsRepository @Inject constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
    private val payloadCache: com.avoqado.pos.core.data.local.PayloadCache,
) {
    private val json = Json { ignoreUnknownKeys = true }

    private val _products = MutableStateFlow<List<Product>>(emptyList())
    val products: StateFlow<List<Product>> = _products.asStateFlow()

    private val _categories = MutableStateFlow<List<ProductCategory>>(emptyList())
    val categories: StateFlow<List<ProductCategory>> = _categories.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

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
    private suspend fun hydrateFromCache(venue: String) {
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
        // Cache primero: la UI pinta al instante aunque no haya red.
        hydrateFromCache(venue)
        // Se cambió de negocio mientras se leía el disco: la petición del negocio nuevo ya va en camino
        // y es la dueña del indicador y del error; ésta no los toca.
        if (!sigueSiendo(venue)) return
        // ¿Lo ve el cajero? La carga que él pidió, siempre; la de fondo, sólo si no hay nada más que mostrar.
        val visible = !enSegundoPlano || _products.value.isEmpty()
        if (visible) {
            _isLoading.value = true
            _error.value = null
        }
        Log.d("📦", "Fetching products for venue: $venue")

        try {
            val token = secureStorage.accessToken ?: return
            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/venues/$venue/products")
                .header("Authorization", "Bearer $token")
                .apply { if (enSegundoPlano) header(ForbiddenInterceptor.BACKGROUND_HEADER, "1") }
                .build()

            val response = withContext(Dispatchers.IO) {
                client.newCall(request).execute()
            }
            if (response.isSuccessful) {
                val body = response.body?.string() ?: return
                val result = json.decodeFromString<ProductsResponse>(body)
                if (!sigueSiendo(venue)) {
                    Log.w("📦", "⏭️ Respuesta de productos de otro negocio ($venue) descartada: se cambió de negocio")
                    return
                }
                // Cada producto lleva la hora del catálogo con que se mostró su precio (también en el caché).
                val activeProducts = result.data.filter { it.active != false }.map { it.copy(catalogAt = result.catalogAt) }
                _products.value = activeProducts

                // Extract unique categories
                val cats = activeProducts
                    .mapNotNull { it.category }
                    .distinctBy { it.id }
                    .sortedBy { it.sortOrder ?: 0 }
                _categories.value = cats

                // Espejo en disco: el próximo arranque sin red carga esto.
                payloadCache.save(
                    com.avoqado.pos.core.data.local.PayloadCache.TYPE_PRODUCTS,
                    venue,
                    json.encodeToString(
                        kotlinx.serialization.builtins.ListSerializer(Product.serializer()),
                        activeProducts,
                    ),
                )

                Log.d("📦", "✅ Loaded ${activeProducts.size} products, ${cats.size} categories")
            } else if (sigueSiendo(venue)) {
                if (visible) _error.value = "Error al cargar productos (${response.code})"
                Log.e("📦", "❌ Products fetch failed: ${response.code}")
            }
        } catch (e: Exception) {
            // Sin red: si el cache ya hidrató, el catálogo sigue completo y NO
            // se muestra error de pantalla — solo queda el log.
            if (_products.value.isNotEmpty()) {
                Log.w("📦", "⚠️ Sin red, operando con catálogo cacheado (${_products.value.size} productos)")
            } else if (sigueSiendo(venue) && visible) {
                _error.value = "Error de conexión al cargar productos"
            }
            Log.e("📦", "❌ Products fetch error: ${e.message}")
        } finally {
            if (visible && sigueSiendo(venue)) _isLoading.value = false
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
        if (query.isBlank()) return _products.value
        val lower = query.lowercase()
        return _products.value.filter {
            it.name.lowercase().contains(lower) ||
                it.sku?.lowercase()?.contains(lower) == true ||
                it.description?.lowercase()?.contains(lower) == true
        }
    }

    // MARK: - Fetch menu categories (GET /dashboard/venues/{id}/menucategories)

    suspend fun fetchMenuCategories(): List<ProductCategory> {
        val venue = secureStorage.venueId ?: return emptyList()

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
                categories
            } else {
                Log.e("📦", "Menu categories fetch failed: $code")
                emptyList()
            }
        } catch (e: Exception) {
            Log.e("📦", "Menu categories error: ${e.message}")
            emptyList()
        }
    }

    // MARK: - Create product (POST /dashboard/venues/{id}/products)

    suspend fun createProduct(request: CreateProductRequest): Result<Product> {
        val venue = secureStorage.venueId ?: return Result.failure(Exception("No venue selected"))

        return try {
            val requestBody = json.encodeToString(CreateProductRequest.serializer(), request)
                .toRequestBody("application/json".toMediaType())

            val httpRequest = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/venues/$venue/products")
                .post(requestBody)
                .build()

            val (code, body) = withContext(Dispatchers.IO) {
                val response = client.newCall(httpRequest).execute()
                response.code to (response.body?.string() ?: "")
            }

            if (code in 200..299) {
                val result = json.decodeFromString<CreateProductResponse>(body)
                val product = result.data
                if (product != null) {
                    // Add to local products list (sólo si seguimos en el negocio donde se creó)
                    if (sigueSiendo(venue)) _products.value = _products.value + product
                    Log.d("📦", "Product created: ${product.name}")
                    Result.success(product)
                } else {
                    Result.failure(Exception("Respuesta invalida del servidor"))
                }
            } else {
                Log.e("📦", "Create product failed: $code - $body")
                Result.failure(
                    Exception(
                        ServerErrorText.fromResponseBody(body, "Error al crear producto ($code)"),
                    ),
                )
            }
        } catch (e: Exception) {
            Log.e("📦", "Create product error: ${e.message}")
            Result.failure(e)
        }
    }

    fun clearCache() {
        _products.value = emptyList()
        _categories.value = emptyList()
        // Una petición del negocio anterior ya no apaga el indicador (ver `sigueSiendo`): se reinicia aquí.
        _isLoading.value = false
        _error.value = null
    }
}
