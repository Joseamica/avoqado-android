package com.avoqado.pos.articles.presentation

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.NO_SABEMOS_SI_SE_GUARDO
import com.avoqado.pos.articles.data.SIN_SABER
import com.avoqado.pos.articles.data.model.AdminCoupon
import com.avoqado.pos.articles.data.model.AdminDiscount
import com.avoqado.pos.articles.data.model.ArticleCategory
import com.avoqado.pos.articles.data.model.ArticleModifier
import com.avoqado.pos.articles.data.model.ArticleProduct
import com.avoqado.pos.articles.data.model.ArticleSection
import com.avoqado.pos.articles.data.model.CreditPack
import com.avoqado.pos.articles.data.model.CreditPackItem
import com.avoqado.pos.articles.data.model.DiscountScope
import com.avoqado.pos.articles.data.model.DiscountType
import com.avoqado.pos.articles.data.model.InventoryMethod
import com.avoqado.pos.articles.data.model.MeasurementUnit
import com.avoqado.pos.articles.data.model.ModifierGroup
import com.avoqado.pos.articles.data.model.ProductOption
import com.avoqado.pos.articles.data.model.ProductType
import com.avoqado.pos.articles.data.model.RawMaterial
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.PlanTier
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.customers.domain.sinAcentos
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import javax.inject.Inject

private const val TAG = "🗂️ ArticlesVM"

@HiltViewModel
class ArticlesViewModel @Inject constructor(
    private val repository: ArticlesRepository,
    private val planManager: PlanManager,
    refreshGateFactory: RefreshGateFactory,
    private val roleManager: RoleManager,
) : ViewModel() {

    // MARK: - Refresco (spec estrategia-de-refresco)

    private val gate = refreshGateFactory.create(viewModelScope)

    private val _isManualRefreshing = MutableStateFlow(false)
    val isManualRefreshing: StateFlow<Boolean> = _isManualRefreshing.asStateFlow()

    // MARK: - Plan gating (Phase ① — UI teaser only)

    /**
     * PROMOTIONS (Pro) gates the discounts + coupons MANAGEMENT screens.
     * Applying an existing discount in the checkout flow is NOT gated — the
     * order flow always works. Fail-open when the plan is unknown.
     */
    val hasPromotions: Boolean
        get() = planManager.hasFeature("PROMOTIONS")

    /** Tier label required for promotions ("Pro") for badges/upsell copy. */
    val promotionsTierLabel: String
        get() = planManager.requiredTierLabel("PROMOTIONS") ?: "Pro"
    val promotionsTier: PlanTier?
        get() = planManager.requiredTier("PROMOTIONS")

    // MARK: - Permisos por botón (hz:5fad4f26:D4)

    /** hz:e255fb63:D1: sin esto la ficha no enseña ni manda el costo, tampoco el que ya estaba en el catálogo guardado. */
    val veCostos: Boolean get() = !roleManager.ocultaCostos

    /** ¿Se le ofrece este botón a quien está adentro? El permiso que el SERVIDOR pide en esa llamada ([AccionDeArticulos]). */
    fun puede(accion: AccionDeArticulos): Boolean = roleManager.puedeEnArticulos(accion.permiso)

    /** Las secciones donde le queda algo que hacer; las demás no se listan. */
    fun seccionesVisibles(): List<ArticleSection> = AccionDeArticulos.seccionesVisibles(::puede)

    /**
     * El mismo candado en la acción, por si llega sin botón (una hoja que ya estaba abierta cuando cambió el permiso):
     * no sale ninguna llamada, deja el motivo donde la hoja ya lo lee y contesta `false`. `true` = hay que detenerse.
     */
    private fun sinPermiso(accion: AccionDeArticulos, onResult: (Boolean) -> Unit = {}): Boolean {
        if (puede(accion)) return false
        repository.setError(accion.motivo)
        onResult(false)
        return true
    }

    // MARK: - Expose repository flows

    val products = repository.products
    val categories = repository.categories
    val modifierGroups = repository.modifierGroups
    val discounts = repository.discounts
    val coupons = repository.coupons
    val creditPacks = repository.creditPacks
    val productOptions = repository.productOptions
    val isLoading = repository.isLoading
    val errorMessage = repository.errorMessage
    /** Sin red, la lista es el catálogo guardado: la pantalla lo DICE (IVA por producto, plan 7). */
    val vistaSinConexion = repository.vistaSinConexion
    /** D7: las listas que el servidor le negó al puesto; su sección lo dice ([avisoDeListaNegada]) en vez del aviso global. */
    val listasNegadas = repository.listasNegadas
    /** hz:00e03653:D16: por qué está vacía una lista (se leyó, falló o aún no contesta); su sección lo dice ([CatalogoSinCargar]). */
    val lecturas = repository.lecturas

    // MARK: - Local state

    /** Arranca en la primera sección que se le enseña (quien sólo administra descuentos no ve «Productos»). */
    private val _selectedSection = MutableStateFlow(seccionesVisibles().firstOrNull() ?: ArticleSection.PRODUCTS)
    val selectedSection: StateFlow<ArticleSection> = _selectedSection.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _isSaving = MutableStateFlow(false)
    val isSaving: StateFlow<Boolean> = _isSaving.asStateFlow()

    /**
     * Emits a user-facing success message after a mutation completes.
     * UI layers show `AvoqadoSuccessToast` and call [clearLastSaveSuccess] when
     * the toast auto-dismisses so the next mutation can re-emit cleanly.
     */
    private val _lastSaveSuccess = MutableStateFlow<String?>(null)
    val lastSaveSuccess: StateFlow<String?> = _lastSaveSuccess.asStateFlow()

    fun clearLastSaveSuccess() { _lastSaveSuccess.value = null }
    fun clearError() { repository.clearError() }

    private val _rawMaterialResults = MutableStateFlow<List<RawMaterial>>(emptyList())
    val rawMaterialResults: StateFlow<List<RawMaterial>> = _rawMaterialResults.asStateFlow()

    /** Por qué «Buscar insumo» no enseña una lista: buscando, sin coincidencias, sin red o falló. */
    private val _avisoDeInsumos = MutableStateFlow<String?>(null)
    val avisoDeInsumos: StateFlow<String?> = _avisoDeInsumos.asStateFlow()

    private var insumos: List<RawMaterial>? = null
    private var cargaDeInsumos: Job? = null
    private var insumoBuscado = ""

    private val _customUnits = MutableStateFlow<List<Pair<String, String>>>(emptyList())
    val customUnits: StateFlow<List<Pair<String, String>>> = _customUnits.asStateFlow()

    // MARK: - Inner data classes

    data class InlineModifier(
        val id: String? = null,
        val name: String,
        val price: Double,
        val isDeleted: Boolean = false,
    )

    data class CreditPackItemInput(
        val productId: String,
        val quantity: Int = 1,
        /** D679: renglón Ilimitado (sólo se conserva: se crea y se cambia en el DASHBOARD). */
        val unlimited: Boolean = false,
    )

    // MARK: - Init
    // La carga inicial la dispara la UI vía el gate (autoRefresh).

    // MARK: - Navigation

    fun selectSection(section: ArticleSection) {
        _selectedSection.value = section
        loadSectionData(section)
    }

    fun loadSectionData(section: ArticleSection) {
        viewModelScope.launch {
            when (section) {
                ArticleSection.PRODUCTS -> {
                    repository.fetchProducts()
                    repository.fetchCategories()
                }
                ArticleSection.CATEGORIES -> {
                    repository.fetchCategories()
                }
                ArticleSection.MODIFIERS -> {
                    repository.fetchModifierGroups()
                }
                ArticleSection.DISCOUNTS -> {
                    repository.fetchDiscounts()
                }
                ArticleSection.COUPONS -> {
                    repository.fetchCoupons()
                    siPuede(puedeLeerDescuentos) { repository.fetchDiscounts() }
                }
                ArticleSection.OPTIONS -> {
                    repository.fetchProductOptions()
                }
                ArticleSection.CREDIT_PACKS -> {
                    repository.fetchCreditPacks()
                    siPuede(puedeLeerElMenu) { repository.fetchProducts() }
                }
                ArticleSection.UNITS -> {
                    // Built-in units are always available; no fetch needed
                }
            }
        }
    }

    /**
     * hz:5fad4f26:D7: ¿quien está adentro puede leer el menú? Una sola regla en la app: [RoleManager.canReadMenu] (`menu:read`,
     * lo que el SERVIDOR pide para listar productos y categorías). Un puesto a la medida puede crear descuentos sin él.
     */
    val puedeLeerElMenu: Boolean
        get() = roleManager.canReadMenu

    /** hz:5fad4f26:D7: ¿puede ver los descuentos (`discounts:read`)? El selector del cupón los necesita. */
    val puedeLeerDescuentos: Boolean
        get() = roleManager.puedeEnArticulos("discounts:read")

    /**
     * hz:5fad4f26:D7: la lista de un SELECTOR (los descuentos del cupón, los productos del paquete) se pide sólo con su permiso
     * de lectura: sin él no sale la petición, así que no hay 403 ni aviso global; el selector dice por qué está vacío.
     */
    private suspend fun siPuede(puede: Boolean, carga: suspend () -> Result<Unit>): Result<Unit> =
        if (puede) carga() else Result.success(Unit)

    /**
     * hz:5fad4f26:D7: los productos y categorías que la hoja de descuento ofrece para elegir. Sin [puedeLeerElMenu] no sale la
     * petición (sin ella no hay 403). Con él van de fondo, como toda lectura de una lista de Artículos: si el servidor aun así
     * dice que no (le quitaron el permiso después de entrar), su 403 no abre el aviso global encima de una hoja permitida.
     */
    fun cargarListasDelDescuento() {
        if (!puedeLeerElMenu) return
        viewModelScope.launch {
            repository.fetchProducts()
            repository.fetchCategories()
        }
    }

    /**
     * Contrato §4.2: sin launch interno; refresca lo que la sección ACTIVA
     * muestra (§10: un gesto que anima sin refrescar lo visible es mentira).
     */
    suspend fun refreshNow(): Result<Unit> = when (_selectedSection.value) {
        ArticleSection.PRODUCTS -> combine(repository.fetchProducts(), repository.fetchCategories())
        ArticleSection.CATEGORIES -> repository.fetchCategories()
        ArticleSection.MODIFIERS -> repository.fetchModifierGroups()
        ArticleSection.DISCOUNTS -> repository.fetchDiscounts()
        ArticleSection.COUPONS -> combine(repository.fetchCoupons(), siPuede(puedeLeerDescuentos) { repository.fetchDiscounts() })
        ArticleSection.OPTIONS -> repository.fetchProductOptions()
        ArticleSection.CREDIT_PACKS -> combine(repository.fetchCreditPacks(), siPuede(puedeLeerElMenu) { repository.fetchProducts() })
        // Unidades integradas: no hay nada remoto que refrescar.
        ArticleSection.UNITS -> Result.success(Unit)
    }

    private fun combine(a: Result<Unit>, b: Result<Unit>): Result<Unit> =
        if (a.isFailure) a else b

    /** Guard §4.5: con una mutación guardándose no se pisa la pantalla. */
    private fun workInProgress(): Boolean = _isSaving.value

    fun autoRefresh() {
        // hz:5fad4f26:D4: si entró otra persona («Cambiar usuario») u otra sucursal, las listas en memoria son de quien salió.
        // Se vacían y se piden ya, sin esperar a que caduque el refresco anterior: si a quien entra el servidor le dice 403,
        // ve la lista vacía y no la del anterior.
        val cambioLaSesion = repository.vaciarSiCambioLaSesion()
        val visibles = seccionesVisibles()
        // Sin nada que administrar no se pide nada: la pantalla lo dice (Codex r2 de D4).
        if (visibles.isEmpty()) return
        if (_selectedSection.value !in visibles) _selectedSection.value = visibles.first()
        viewModelScope.launch {
            // Sin lectura (nadie la ha pedido, o se vació al entrar otra persona) dice «Cargando»: se pide aunque [gate] la dé por fresca.
            val sinLeer = _selectedSection.value !in repository.lecturas.value
            gate.run(workInProgress = ::workInProgress, manual = cambioLaSesion || sinLeer, block = ::refreshNow)
        }
    }

    /**
     * hz:00e03653:D16: «Reintentar» pide ya la sección que se ve. Por [gate] se quedaba esperando la carga colgada de OTRA sección
     * y volvía a «Sin conexión» sin haber pedido ésta.
     */
    fun reintentar() = loadSectionData(_selectedSection.value)

    fun manualRefresh() {
        viewModelScope.launch {
            _isManualRefreshing.value = true
            try {
                gate.run(workInProgress = ::workInProgress, manual = true, block = ::refreshNow)
            } finally {
                _isManualRefreshing.value = false
            }
        }
    }

    fun updateSearch(query: String) {
        _searchQuery.value = query
    }

    // MARK: - Products CRUD

    fun createProduct(
        name: String,
        description: String? = null,
        type: ProductType,
        categoryId: String? = null,
        sku: String? = null,
        gtin: String? = null,
        price: Double? = null,
        cost: Double? = null,
        isActive: Boolean,
        trackInventory: Boolean,
        inventoryMethod: String? = null,
        unit: String? = null,
        /** Sólo cuenta en un servicio de cita, el único tipo que la muestra (D4: antes se perdía). */
        durationMinutes: Int? = null,
        onResult: (Boolean) -> Unit = {},
    ) {
        if (sinPermiso(AccionDeArticulos.CREAR_PRODUCTO, onResult)) return
        viewModelScope.launch {
            _isSaving.value = true
            try {
                repository.clearError()
                // IVA por producto, plan 7 (D2): la app nunca manda IVA. Se cambia en el dashboard; un alta nace al 16 % (default del servidor).
                val datos = buildJsonObject {
                    put("name", name.trim())
                    if (description != null) put("description", description)
                    put("type", type.name)
                    if (categoryId != null) put("categoryId", categoryId)
                    if (sku != null) put("sku", sku)
                    if (gtin != null) put("gtin", gtin)
                    if (price != null) put("price", price)
                    if (cost != null) put("cost", cost)
                    put("active", isActive)
                    put("trackInventory", trackInventory)
                    if (inventoryMethod != null) put("inventoryMethod", inventoryMethod)
                    if (unit != null) put("unit", unit)
                    if (type == ProductType.APPOINTMENTS_SERVICE && durationMinutes != null) put("durationMinutes", durationMinutes)
                }
                val success = repository.createProduct(datos.toString())
                Log.d(TAG, if (success) "✅ Product created" else "❌ Product creation failed")
                if (success) _lastSaveSuccess.value = "¡Producto creado!"
                onResult(success)
                if (!success && repository.errorMessage.value.isNullOrBlank()) {
                    repository.setError("No se pudo guardar. Intenta de nuevo.")
                }
            } finally {
                _isSaving.value = false
            }
        }
    }

    /**
     * hz:e8fc64b1:D7: manda sólo lo que se ve distinto de como se abrió la ficha. Mandarla entera regresaba el precio y el costo que
     * otra persona acababa de cambiar, porque la ficha se abre con la lista que la tablet ya tenía.
     */
    fun updateProduct(
        productId: String,
        name: String,
        description: String? = null,
        type: ProductType,
        categoryId: String? = null,
        sku: String? = null,
        gtin: String? = null,
        price: Double? = null,
        cost: Double? = null,
        isActive: Boolean,
        trackInventory: Boolean,
        inventoryMethod: String? = null,
        unit: String? = null,
        /** Sólo cuenta en un servicio de cita; `null` la borra (D4: antes se perdía al editar). */
        durationMinutes: Int? = null,
        /** La ficha se abrió desde el catálogo guardado (sin red): trae datos viejos y no se guarda (r2 R2-14). */
        abiertaSinConexion: Boolean = false,
        /** El producto con el que se abrió la ficha. Vaciar un dato que traía lo borra (hz:8241b8ca:D6). */
        abiertaCon: ArticleProduct? = null,
        /** Lo que ya mandó esta ficha en guardados que fallaron: pudo quedar guardado aunque se perdiera la respuesta. Es de la ficha: se va con ella. */
        enDuda: MutableSet<String> = mutableSetOf(),
        onResult: (Boolean) -> Unit = {},
    ) {
        if (sinPermiso(AccionDeArticulos.EDITAR_PRODUCTO, onResult)) return
        if (abiertaSinConexion) { repository.clearError(); onResult(false); return } // r2 R2-14: la ficha trae datos viejos (sin motivo viejo: la hoja lee errorMessage)
        viewModelScope.launch {
            _isSaving.value = true
            try {
                repository.clearError()
                // IVA por producto, plan 7 (D2): la app nunca manda IVA. Se cambia en el dashboard; un alta nace al 16 % (default del servidor).
                // Lo que no se enseña (inventario apagado, unidad por receta, duración de lo que no es servicio) no viaja, tampoco si quedó en duda.
                val ocultos = setOfNotNull(
                    "inventoryMethod".takeIf { inventoryMethod == null },
                    "unit".takeIf { unit == null },
                    "durationMinutes".takeIf { type != ProductType.APPOINTMENTS_SERVICE },
                    "cost".takeIf { !veCostos },
                )
                val enPantalla = (abiertaCon ?: ArticleProduct(id = productId)).copy(
                    name = name, description = description, type = type.name, categoryId = categoryId, sku = sku, gtin = gtin,
                    price = price, cost = cost, active = isActive, trackInventory = trackInventory,
                    inventoryMethod = inventoryMethod, unit = unit, durationMinutes = durationMinutes,
                ).comoLaEnsenaLaFicha() - ocultos
                // ponytail: cualquier fallo cuenta como duda, también un rechazo claro del SERVIDOR; volver a mandar lo que se ve no daña.
                val datos = soloLoQueCambio(abiertaCon?.comoLaEnsenaLaFicha().orEmpty(), enPantalla, enDuda, INVENTARIO)
                    .filter { (llave, valor) -> valor != JsonNull || llave in SE_PUEDEN_BORRAR }
                if (datos.isEmpty()) { onResult(true); return@launch }
                // El precio que se vio era por pieza o por kilo: si ya es lo otro, el SERVIDOR lo rechaza en vez de cambiarle el sentido.
                val formaDeVenta = abiertaCon?.soldByWeight?.takeIf { datos.keys.any { it in SEGUN_LA_FORMA_DE_VENTA } }
                val payload = JsonObject(
                    if (formaDeVenta == null) datos else datos + ("expectedSoldByWeight" to JsonPrimitive(formaDeVenta)),
                ).toString()
                val success = repository.updateProduct(productId, payload)
                if (!success) enDuda += datos.keys
                Log.d(TAG, if (success) "✅ Product $productId updated" else "❌ Product update failed")
                if (success) _lastSaveSuccess.value = "¡Producto actualizado!"
                onResult(success)
                if (!success && repository.errorMessage.value.isNullOrBlank()) {
                    repository.setError("No se pudo guardar. Intenta de nuevo.")
                }
            } finally {
                _isSaving.value = false
            }
        }
    }

    fun deleteProduct(productId: String) {
        if (sinPermiso(AccionDeArticulos.ELIMINAR_PRODUCTO)) return
        viewModelScope.launch {
            val success = repository.deleteProduct(productId)
            if (success) _lastSaveSuccess.value = "¡Producto eliminado!"
        }
    }

    /**
     * Guarda una hoja y le contesta si entró. Sin nada que mandar ([datos] vacío) cierra. Lo que sale queda en [enDuda] mientras la hoja siga
     * abierta: pudo quedar guardado aunque se perdiera la respuesta. Si no entró se relee la lista, ya con el aviso a la vista: «vuelve a
     * abrirlo» o «búscalo en la lista» no sirven con la vieja.
     */
    private fun guardar(
        datos: Map<String, JsonElement>,
        onResult: (Boolean) -> Unit,
        releer: suspend () -> Result<Unit>,
        enDuda: MutableSet<String> = mutableSetOf(),
        enviar: suspend (String) -> Boolean,
    ) {
        viewModelScope.launch {
            _isSaving.value = true
            try {
                repository.clearError()
                enDuda += datos.keys
                val entro = datos.isEmpty() || enviar(JsonObject(datos).toString())
                if (!entro) releerTrasUnFallo(releer)
                onResult(entro)
            } finally {
                _isSaving.value = false
            }
        }
    }

    /**
     * Tras un fallo la lista se relee aparte. Si no se sabe si entró, el aviso la espera un poco: manda a revisar la lista o a volver a abrir la
     * ficha, y ahí tiene que estar ya lo guardado (hz:212e7ce1:D2, Codex r3 #2).
     */
    private suspend fun releerTrasUnFallo(releer: suspend () -> Result<Unit>) {
        val motivo = repository.errorMessage.value
        val lectura = viewModelScope.launch { insistirEnLeer(releer) }
        if (motivo !in SIN_SABER) return
        withTimeoutOrNull(5_000) { lectura.join() }
        motivo?.let(repository::setError)
    }

    /** El corte que tiró el guardado suele seguir un rato: se insiste, o la lista se queda vieja y lo que sí se creó no sale en ella. */
    private suspend fun insistirEnLeer(releer: suspend () -> Result<Unit>) {
        // Los primeros caben en lo que espera el aviso ([releerTrasUnFallo]): un corte de un segundo no deja la ficha vieja (Codex r4 #4).
        // ponytail: unos 25 s en total; si el corte dura más, la lista se jala a mano.
        for (segundos in longArrayOf(0, 1, 2, 4, 8, 10)) {
            delay(segundos * 1_000)
            if (releer().isSuccess) return
        }
    }

    // MARK: - Categories CRUD

    fun createCategory(
        name: String,
        description: String? = null,
        color: String? = null,
        onResult: (Boolean) -> Unit = {},
    ) {
        if (sinPermiso(AccionDeArticulos.CREAR_CATEGORIA, onResult)) return
        val datos = buildJsonObject {
            put("name", name)
            if (description != null) put("description", description)
            if (color != null) put("color", color)
        }
        guardar(datos, onResult, repository::fetchCategories, enviar = repository::createCategory)
    }

    fun updateCategory(
        categoryId: String,
        name: String,
        description: String? = null,
        color: String? = null,
        /** hz:212e7ce1:D2: la categoría con la que se abrió la hoja; sólo viaja lo distinto. Vaciar un dato que traía lo borra (hz:00e03653:D13). */
        abiertaCon: ArticleCategory? = null,
        /** Lo que ya mandó esta hoja (como en [updateProduct]). */
        enDuda: MutableSet<String> = mutableSetOf(),
        onResult: (Boolean) -> Unit = {},
    ) {
        if (sinPermiso(AccionDeArticulos.EDITAR_CATEGORIA, onResult)) return
        val enPantalla = ArticleCategory(categoryId, name = name, color = color, description = description)
        val datos = soloLoQueCambio(abiertaCon?.comoLaEnsenaLaFicha().orEmpty(), enPantalla.comoLaEnsenaLaFicha(), enDuda)
        guardar(datos, onResult, repository::fetchCategories, enDuda) { repository.updateCategory(categoryId, it) }
    }

    fun deleteCategory(categoryId: String) {
        if (sinPermiso(AccionDeArticulos.ELIMINAR_CATEGORIA)) return
        viewModelScope.launch {
            repository.deleteCategory(categoryId)
        }
    }

    // MARK: - Modifier Groups CRUD

    fun createModifierGroup(
        name: String,
        required: Boolean,
        allowMultiple: Boolean,
        minSelections: Int? = null,
        maxSelections: Int? = null,
        modifiers: List<InlineModifier>,
        onResult: (Boolean) -> Unit = {},
    ) {
        if (sinPermiso(AccionDeArticulos.CREAR_MODIFICADORES, onResult)) return
        // Lo que el SERVIDOR rechazaría de una opción se revisa ANTES del primer envío: el grupo no queda a medias (Codex r2 de D4).
        motivoDeOpcionInvalida(modifiers)?.let { repository.setError(it); onResult(false); return }
        val datos = buildJsonObject {
            put("name", name)
            put("required", required)
            put("allowMultiple", allowMultiple)
            if (minSelections != null) put("minSelections", minSelections)
            if (maxSelections != null) put("maxSelections", maxSelections)
            putJsonArray("modifiers") {
                modifiers.forEach { m ->
                    add(buildJsonObject {
                        put("name", m.name)
                        put("price", m.price)
                    })
                }
            }
        }
        guardar(datos, onResult, repository::fetchModifierGroups, enviar = repository::createModifierGroup)
    }

    fun updateModifierGroup(
        groupId: String,
        name: String,
        required: Boolean,
        allowMultiple: Boolean,
        minSelections: Int? = null,
        maxSelections: Int? = null,
        originalModifiers: List<ArticleModifier>,
        currentModifiers: List<InlineModifier>,
        onModificadorCreado: (indice: Int, id: String) -> Unit = { _, _ -> },
        /** hz:5fad4f26:D10: las opciones que el SERVIDOR no dejó quitar; la hoja las vuelve a enseñar. */
        onSiguenActivas: (ids: List<String>) -> Unit = {},
        /** hz:212e7ce1:D2: el grupo con el que se abrió la hoja; sólo viaja lo distinto. */
        abiertoCon: ModifierGroup? = null,
        /** Lo que ya mandó esta hoja, también lo que entró antes de que fallara otro paso; de una opción, «id.dato». */
        enDuda: MutableSet<String> = mutableSetOf(),
        onResult: (Boolean) -> Unit = {},
    ) {
        if (sinPermiso(AccionDeArticulos.EDITAR_MODIFICADORES, onResult)) return
        // Lo que el SERVIDOR rechazaría de una opción se revisa ANTES del primer envío: el grupo no queda a medias (Codex r2 de D4).
        motivoDeOpcionInvalida(currentModifiers)?.let { repository.setError(it); onResult(false); return }
        // Y lo que rechazaría del grupo: las opciones ya se guardan antes que él (Codex r4 de D4).
        motivoDeGrupoInvalido(name, allowMultiple, minSelections, maxSelections)?.let { repository.setError(it); onResult(false); return }
        // Una opción nueva es otra llamada con otro permiso (`menu:create`): se revisa antes de tocar nada, para no dejar el
        // nombre del grupo guardado y la opción rechazada (guardado a medias, Codex r1 de D3).
        if (currentModifiers.any { it.id == null && !it.isDeleted } && sinPermiso(AccionDeArticulos.CREAR_MODIFICADORES, onResult)) return
        viewModelScope.launch {
            _isSaving.value = true
            var guardado = false
            val respaldo = "No se pudo guardar el grupo de modificadores. Intenta de nuevo."
            try {
                repository.clearError()
                // hz:5fad4f26:D10: si quitar opciones deja el grupo sin vender lo decide el SERVIDOR al archivar (`minimoDelGrupo.ts`, que
                // cuenta las que se repiten y la hoja no ve); su motivo se queda en la hoja. Contar filas aquí bloqueaba de más.
                // Vaciar el «Mín» que traía = sin mínimo (hz:00e03653:D13): el SERVIDOR no acepta `null` ahí, es 0, o 1 si es obligatorio.
                // Vaciar el «Máx» = sin máximo, `null`.
                val viajan = soloLoQueCambio(
                    abiertoCon?.comoLaEnsenaLaFicha().orEmpty(),
                    ModifierGroup(
                        groupId, name = name, required = required, allowMultiple = allowMultiple, minSelections = minSelections, maxSelections = maxSelections,
                    ).comoLaEnsenaLaFicha(),
                    enDuda,
                    if (allowMultiple) REGLA_DEL_GRUPO else REGLA_DE_UNA_SOLA,
                )
                // Con una sola opción no se ven. El máximo no limita nada: no viaja. El mínimo lo ajusta el SERVIDOR al apagar «Permitir múltiples»;
                // viaja con «Requerido» o si esta hoja ya mandó otro, que se quedaría escondido (hz:212e7ce1:D2, Codex r1 #8, r2 #1 y #2).
                val datos = when {
                    allowMultiple -> viajan
                    "required" in viajan || "minSelections" in enDuda -> viajan - "maxSelections"
                    else -> viajan - "maxSelections" - "minSelections"
                }
                // Se detiene en el primer paso rechazado: el repositorio ya dejó el motivo y la hoja se queda abierta.
                // Orden (Codex r3 de D4): primero las opciones, luego el grupo (nombre, mínimo) y al final archivar. Un corte a la
                // mitad deja de más opciones, nunca un mínimo que las opciones vivas no alcanzan: la caja sigue pudiendo vender.
                guardado = guardarOpciones(groupId, originalModifiers, currentModifiers, enDuda, onModificadorCreado) && (
                    datos.isEmpty() || run {
                        enDuda += datos.keys
                        repository.updateModifierGroup(groupId, JsonObject(datos).toString())
                    }
                ) && archivarQuitadas(groupId, originalModifiers, currentModifiers, onSiguenActivas)
                if (!guardado && repository.errorMessage.value.isNullOrBlank()) {
                    repository.setError(respaldo)
                }
                Log.d(TAG, if (guardado) "✅ Modifier group $groupId fully updated" else "❌ Modifier group $groupId not fully updated")
                if (!guardado) releerTrasUnFallo(repository::fetchModifierGroups)
                onResult(guardado)
            } catch (e: Exception) {
                Log.e(TAG, "❌ Modifier group update failed: ${e.message}")
                if (repository.errorMessage.value.isNullOrBlank()) {
                    repository.setError(respaldo)
                }
                onResult(false)
            } finally {
                _isSaving.value = false
            }
        }
    }

    /**
     * Aplica la hoja a los modificadores del grupo, paso por paso, y devuelve false en el primero que se rechace. De una opción que ya
     * existía viaja sólo su nombre o su precio, y sólo si cambió (hz:212e7ce1:D2).
     *
     * Cada alta le avisa a la hoja el id que recibió, con su índice en [currentModifiers], antes del siguiente paso: en un
     * reintento esa fila ya trae `id` y va por PATCH.
     *
     * Eliminar un modificador lo ARCHIVA (`active: false`, founder 9-nov, igual que Toast y que los productos): así el reporte,
     * las ligas de pago ya enviadas y una venta hecha sin red que lo traiga siguen valiendo. Se archiva lo que la hoja abrió y ya
     * no conserva, y lo que ella misma creó y luego quitó; lo que sólo esté en la lista viva pudo agregarlo otro aparato, y no
     * se toca. Lo ya archivado o inexistente se salta. Archivar va al final: si un alta falla, el grupo no se queda sin la
     * opción que se iba a reemplazar.
     */
    private suspend fun guardarOpciones(
        groupId: String,
        originalModifiers: List<ArticleModifier>,
        currentModifiers: List<InlineModifier>,
        enDuda: MutableSet<String>,
        onModificadorCreado: (indice: Int, id: String) -> Unit,
    ): Boolean {
        for ((indice, modifier) in currentModifiers.withIndex()) {
            if (modifier.isDeleted) continue

            val enPantalla = ArticleModifier(modifier.id.orEmpty(), name = modifier.name, price = modifier.price).comoLaEnsenaLaFicha() - "active"
            if (modifier.id != null) {
                val alAbrir = originalModifiers.firstOrNull { it.id == modifier.id }?.comoLaEnsenaLaFicha().orEmpty()
                val datos = soloLoQueCambio(alAbrir, enPantalla, enPantalla.keys.filterTo(mutableSetOf()) { "${modifier.id}.$it" in enDuda })
                if (datos.isEmpty()) continue
                enDuda += datos.keys.map { "${modifier.id}.$it" }
                if (!repository.updateModifier(groupId, modifier.id, JsonObject(datos).toString())) return false
            } else {
                // Si el POST llegó y se perdió la respuesta, el reintento puede duplicar: esta ruta no tiene llave de idempotencia.
                val idCreado = repository.addModifierToGroup(groupId, JsonObject(enPantalla).toString()) ?: return false
                onModificadorCreado(indice, idCreado)
            }
        }
        return true
    }

    /** Archiva lo que la hoja quitó (ver [guardarOpciones]); va al final, después del grupo. */
    private suspend fun archivarQuitadas(
        groupId: String,
        originalModifiers: List<ArticleModifier>,
        currentModifiers: List<InlineModifier>,
        onSiguenActivas: (List<String>) -> Unit,
    ): Boolean {
        val listaViva = repository.modifierGroups.value.firstOrNull { it.id == groupId }?.modifiers
        val archivables = (listaViva ?: originalModifiers).filter { it.active != false }.map { it.id }.toSet()
        // Lo que creó esta hoja puede no estar en la lista: el alta entró y la relectura no (hz:212e7ce1:D2, Codex r1 #1).
        val conocidos = (listaViva.orEmpty() + originalModifiers).map { it.id }.toSet()
        val seQuedan = currentModifiers.filterNot { it.isDeleted }.mapNotNull { it.id }.toSet()
        val quitados = (originalModifiers.map { it.id } + currentModifiers.filter { it.isDeleted }.mapNotNull { it.id }).distinct()
        val aArchivar = quitados.filter { it !in seQuedan && (it in archivables || it !in conocidos) }
        // El mínimo lo revisa el SERVIDOR en cada archivado, bajo el candado del grupo (también si otro aparato apagó opciones).
        val archivar = buildJsonObject { put("active", false) }.toString()
        for (id in aArchivar) {
            if (!repository.updateModifier(groupId, id, archivar)) {
                return avisarQueSiguen(groupId, aArchivar, originalModifiers, currentModifiers, onSiguenActivas)
            }
        }
        return true
    }

    /**
     * hz:5fad4f26:D10 (Codex r1 #3): el SERVIDOR no dejó quitar una opción cuando lo demás de la hoja (nombre, precios, el grupo) ya se
     * guardó. «No se pudo guardar» a secas mentía y la hoja la seguía escondiendo: se recarga el grupo, se le regresan a la hoja las que
     * siguen activas y se dice qué sí se guardó y por qué siguen.
     *
     * Codex r2 #6: si la relectura dice que ya no queda ninguna activa (el archivado llegó y se perdió la respuesta), es un guardado
     * completo: devuelve true y limpia el error del paso perdido.
     */
    private suspend fun avisarQueSiguen(
        groupId: String,
        aArchivar: List<String>,
        originalModifiers: List<ArticleModifier>,
        currentModifiers: List<InlineModifier>,
        onSiguenActivas: (List<String>) -> Unit,
    ): Boolean {
        val motivo = repository.errorMessage.value.orEmpty()
        // hz:5fad4f26:D10 (Codex r3 #6): sólo cuenta ESTA relectura; si falló, la lista en memoria puede ser de una consulta anterior y no
        // confirma nada.
        val releido = repository.fetchModifierGroups().isSuccess
        // La relectura pudo tardar más que el aviso de abajo, que al irse limpia el motivo (hz:212e7ce1:D2, Codex r1 #5).
        if (motivo.isNotBlank()) repository.setError(motivo)
        // Sin releer no se sabe cuáles siguen: alguna pudo archivarse ya, aquí o en un intento anterior (Codex r1 #4). Para la hoja siguen
        // quitadas: «Guardar» otra vez las archiva, y repetirlo no daña.
        if (!releido) return false
        val vivas = repository.modifierGroups.value.firstOrNull { it.id == groupId }?.modifiers
        val siguen = aArchivar.filter { id -> vivas?.firstOrNull { it.id == id }?.active != false }
        if (siguen.isEmpty()) {
            repository.clearError()
            return true
        }
        // Se cortó a media petición: igual, «Guardar» otra vez las archiva, como dice el aviso.
        if (motivo == NO_SABEMOS_SI_SE_GUARDO) return false
        onSiguenActivas(siguen)
        // Sin motivo del SERVIDOR (p. ej. se cortó la red) queda el texto propio de la hoja.
        if (motivo.isBlank()) return false
        val nombres = siguen.joinToString(", ") { id ->
            "«${originalModifiers.firstOrNull { it.id == id }?.name ?: currentModifiers.firstOrNull { it.id == id }?.name ?: id}»"
        }
        val siguenActivas = if (siguen.size == 1) "sigue activa" else "siguen activas"
        repository.setError("Se guardaron los demás cambios. $nombres $siguenActivas: $motivo")
        return false
    }

    fun deleteModifierGroup(groupId: String) {
        if (sinPermiso(AccionDeArticulos.ELIMINAR_MODIFICADORES)) return
        viewModelScope.launch {
            repository.deleteModifierGroup(groupId)
        }
    }

    // MARK: - Individual Modifier

    fun updateModifier(
        groupId: String,
        modifierId: String,
        name: String,
        price: Double,
        active: Boolean,
        rawMaterialId: String? = null,
        inventoryMode: String? = null,
        quantityPerUnit: Double? = null,
        unit: String? = null,
        /** Descuenta en la unidad del propio insumo: va `null` explícito, porque sin el campo el SERVIDOR deja la del insumo anterior. */
        enLaUnidadDelInsumo: Boolean = false,
        /**
         * `false` = la persona no tocó nada del inventario: no viaja ningún campo y el SERVIDOR conserva lo suyo, que puede ser más
         * nuevo que lo que esta hoja abrió (el panel lo pasó de 30 g a 0.03 kg, o ligó un insumo).
         */
        tocaInventario: Boolean = true,
        /** hz:212e7ce1:D2: el extra con el que se abrió la hoja; del nombre, el precio y «Activo» sólo viaja lo distinto. */
        abiertoCon: ArticleModifier? = null,
        /** Lo que ya mandó esta hoja (como en [updateProduct]). */
        enDuda: MutableSet<String> = mutableSetOf(),
        onResult: (Boolean) -> Unit = {},
    ) {
        if (sinPermiso(AccionDeArticulos.EDITAR_MODIFICADORES, onResult)) return
        val enPantalla = ArticleModifier(modifierId, name = name, price = price, active = active)
        val inventario = buildJsonObject {
            if (!tocaInventario) return@buildJsonObject
            if (rawMaterialId != null) {
                put("rawMaterialId", rawMaterialId)
                if (inventoryMode != null) put("inventoryMode", inventoryMode)
                if (quantityPerUnit != null) put("quantityPerUnit", quantityPerUnit)
                if (enLaUnidadDelInsumo) put("unit", JsonNull) else if (unit != null) put("unit", unit)
            } else {
                put("rawMaterialId", JsonNull)
                put("inventoryMode", JsonNull)
                put("quantityPerUnit", JsonNull)
                put("unit", JsonNull)
            }
        }
        val datos = soloLoQueCambio(abiertoCon?.comoLaEnsenaLaFicha().orEmpty(), enPantalla.comoLaEnsenaLaFicha(), enDuda) + inventario
        guardar(datos, onResult, repository::fetchModifierGroups, enDuda) { repository.updateModifier(groupId, modifierId, it) }
    }

    // MARK: - Raw Material Search

    /**
     * hz:00e03653:D6: la lista se pide una vez y se filtra aquí con lo ÚLTIMO que se escribió, así que una respuesta que tarda no
     * pisa a la búsqueda nueva. Si falló, la siguiente letra la vuelve a pedir.
     */
    fun searchRawMaterials(query: String) {
        insumoBuscado = query.trim()
        pintarInsumos()
        if (insumoBuscado.length < 2 || insumos != null || cargaDeInsumos?.isActive == true) return
        cargaDeInsumos = viewModelScope.launch {
            repository.fetchRawMaterials()
                .onSuccess { insumos = it; pintarInsumos() }
                .onFailure { if (insumoBuscado.length >= 2) _avisoDeInsumos.value = it.message }
        }
    }

    private fun pintarInsumos() {
        val lista = insumos
        val texto = sinAcentos(insumoBuscado)
        val hallados = if (texto.length < 2) emptyList() else lista.orEmpty().filter {
            texto in sinAcentos(it.name) || texto in sinAcentos(it.sku.orEmpty())
        }
        _rawMaterialResults.value = hallados
        _avisoDeInsumos.value = when {
            texto.length < 2 || hallados.isNotEmpty() -> null
            lista == null -> "Buscando…"
            else -> "No hay insumos con «$insumoBuscado»."
        }
    }

    /** Al abrir la hoja y al elegir: la siguiente búsqueda empieza limpia y con la lista al día. */
    fun clearRawMaterialResults() {
        cargaDeInsumos?.cancel()
        cargaDeInsumos = null
        insumos = null
        insumoBuscado = ""
        pintarInsumos()
    }

    // MARK: - Discounts CRUD

    fun createDiscount(
        name: String,
        type: DiscountType,
        value: Double,
        scope: DiscountScope,
        active: Boolean,
        requiresApproval: Boolean,
        targetItemIds: List<String> = emptyList(),
        targetCategoryIds: List<String> = emptyList(),
        onResult: (Boolean) -> Unit = {},
    ) {
        if (sinPermiso(AccionDeArticulos.CREAR_DESCUENTO, onResult)) return
        val datos = fichaDelDescuento(name, type, value, active, requiresApproval) + alcanceDelDescuento(scope, targetItemIds, targetCategoryIds)
        guardar(datos, onResult, repository::fetchDiscounts, enviar = repository::createDiscount)
    }

    fun updateDiscount(
        discountId: String,
        name: String,
        type: DiscountType,
        value: Double,
        scope: DiscountScope,
        active: Boolean,
        requiresApproval: Boolean,
        /** `null`: no se ven, y el SERVIDOR conserva los que tenga (hz:212e7ce1:D2). */
        targetItemIds: List<String>? = emptyList(),
        targetCategoryIds: List<String>? = emptyList(),
        /**
         * hz:5fad4f26:D7 (Codex r1): `false` si la persona no tocó el alcance ni su selección. Entonces no se mandan `scope` ni
         * los ids: el servidor escribe lo que llega, y reenviar lo que había al abrir deshacía un cambio que el dueño hizo en
         * el panel mientras tanto.
         */
        enviarAlcance: Boolean = true,
        /** hz:212e7ce1:D2: el descuento con el que se abrió la hoja; de lo demás también viaja sólo lo distinto. */
        abiertoCon: AdminDiscount? = null,
        /** Lo que ya mandó esta hoja (como en [updateProduct]). */
        enDuda: MutableSet<String> = mutableSetOf(),
        onResult: (Boolean) -> Unit = {},
    ) {
        if (sinPermiso(AccionDeArticulos.EDITAR_DESCUENTO, onResult)) return
        val alAbrir = abiertoCon?.let { fichaDelDescuento(it.name, it.discountType, it.value, it.active ?: true, it.requiresApproval ?: false) }.orEmpty()
        val enPantalla = fichaDelDescuento(name, type, value, active, requiresApproval)
        val alcance = if (enviarAlcance) alcanceDelDescuento(scope, targetItemIds, targetCategoryIds) else emptyMap()
        guardar(soloLoQueCambio(alAbrir, enPantalla, enDuda, TIPO_Y_NUMERO) + alcance, onResult, repository::fetchDiscounts, enDuda) {
            repository.updateDiscount(discountId, it)
        }
    }

    fun deleteDiscount(discountId: String) {
        if (sinPermiso(AccionDeArticulos.ELIMINAR_DESCUENTO)) return
        viewModelScope.launch {
            repository.deleteDiscount(discountId)
        }
    }

    // MARK: - Coupons CRUD

    fun createCoupon(
        code: String,
        discountId: String,
        maxUses: Int? = null,
        maxUsesPerCustomer: Int? = null,
        active: Boolean,
        onResult: (Boolean) -> Unit = {},
    ) {
        if (sinPermiso(AccionDeArticulos.CREAR_CUPON, onResult)) return
        val datos = buildJsonObject {
            put("code", code.uppercase())
            put("discountId", discountId)
            if (maxUses != null) put("maxUses", maxUses)
            if (maxUsesPerCustomer != null) put("maxUsesPerCustomer", maxUsesPerCustomer)
            put("active", active)
        }
        guardar(datos, onResult, repository::fetchCoupons, enviar = repository::createCoupon)
    }

    /** El descuento de un cupón no se cambia: el SERVIDOR no lo escribe, así que ni se pide. */
    fun updateCoupon(
        couponId: String,
        code: String,
        maxUses: Int? = null,
        maxUsesPerCustomer: Int? = null,
        active: Boolean,
        /** hz:212e7ce1:D2: el cupón con el que se abrió la hoja; sólo viaja lo distinto. Vaciar un límite que traía lo quita (`null`). */
        abiertoCon: AdminCoupon? = null,
        /** Lo que ya mandó esta hoja (como en [updateProduct]). */
        enDuda: MutableSet<String> = mutableSetOf(),
        onResult: (Boolean) -> Unit = {},
    ) {
        if (sinPermiso(AccionDeArticulos.EDITAR_CUPON, onResult)) return
        val enPantalla = AdminCoupon(couponId, code = code, maxUses = maxUses, maxUsesPerCustomer = maxUsesPerCustomer, active = active)
        val datos = soloLoQueCambio(abiertoCon?.comoLaEnsenaLaFicha().orEmpty(), enPantalla.comoLaEnsenaLaFicha(), enDuda)
        guardar(datos, onResult, repository::fetchCoupons, enDuda) { repository.updateCoupon(couponId, it) }
    }

    fun deleteCoupon(couponId: String) {
        if (sinPermiso(AccionDeArticulos.ELIMINAR_CUPON)) return
        viewModelScope.launch {
            repository.deleteCoupon(couponId)
        }
    }

    // MARK: - Credit Packs CRUD

    fun createCreditPack(
        name: String,
        description: String? = null,
        price: Double,
        validityDays: Int? = null,
        maxPerCustomer: Int? = null,
        active: Boolean,
        items: List<CreditPackItemInput>,
        onResult: (Boolean) -> Unit = {},
    ) {
        if (sinPermiso(AccionDeArticulos.CREAR_PAQUETE, onResult)) return
        val datos = buildJsonObject {
            put("name", name)
            if (description != null) put("description", description)
            put("price", price)
            if (validityDays != null) put("validityDays", validityDays)
            if (maxPerCustomer != null) put("maxPerCustomer", maxPerCustomer)
            put("active", active)
            put("items", renglonesDelPaquete(items))
        }
        guardar(datos, onResult, repository::fetchCreditPacks, enviar = repository::createCreditPack)
    }

    fun updateCreditPack(
        packId: String,
        name: String,
        description: String? = null,
        price: Double,
        validityDays: Int? = null,
        maxPerCustomer: Int? = null,
        active: Boolean,
        /** Null = la persona no tocó los renglones: no se mandan y el SERVIDOR conserva los suyos ([renglonesSiCambiaron]). */
        items: List<CreditPackItemInput>?,
        /**
         * hz:212e7ce1:D2: el paquete con el que se abrió la hoja; sólo viaja lo distinto. Vaciar la descripción, los días o el límite que traía
         * los quita (`null`). Lo ya vendido conserva su fecha.
         */
        abiertoCon: CreditPack? = null,
        /** Lo que ya mandó esta hoja (como en [updateProduct]). */
        enDuda: MutableSet<String> = mutableSetOf(),
        onResult: (Boolean) -> Unit = {},
    ) {
        if (sinPermiso(AccionDeArticulos.EDITAR_PAQUETE, onResult)) return
        val enPantalla = CreditPack(
            packId, name = name, description = description, price = price, validityDays = validityDays, maxPerCustomer = maxPerCustomer, active = active,
        )
        val datos = soloLoQueCambio(abiertoCon?.comoLaEnsenaLaFicha().orEmpty(), enPantalla.comoLaEnsenaLaFicha(), enDuda)
        val renglones = items?.let { mapOf("items" to renglonesDelPaquete(it)) }.orEmpty()
        guardar(datos + renglones, onResult, repository::fetchCreditPacks, enDuda) { repository.updateCreditPack(packId, it) }
    }

    fun deleteCreditPack(packId: String) {
        if (sinPermiso(AccionDeArticulos.ELIMINAR_PAQUETE)) return
        viewModelScope.launch {
            repository.deleteCreditPack(packId)
        }
    }

    // MARK: - Product Options CRUD

    fun createProductOption(
        name: String,
        values: List<String>,
        onResult: (Boolean) -> Unit = {},
    ) {
        if (sinPermiso(AccionDeArticulos.CAMBIAR_OPCIONES, onResult)) return
        val datos = buildJsonObject {
            put("name", name)
            putJsonArray("values") {
                values.forEach { v ->
                    add(buildJsonObject { put("name", v) })
                }
            }
        }
        guardar(datos, onResult, repository::fetchProductOptions, enviar = repository::createProductOption)
    }

    fun deleteProductOption(optionId: String) {
        if (sinPermiso(AccionDeArticulos.CAMBIAR_OPCIONES)) return
        viewModelScope.launch {
            repository.deleteProductOption(optionId)
        }
    }

    // MARK: - Custom Units (local)

    fun addCustomUnit(name: String, abbreviation: String) {
        val current = _customUnits.value.toMutableList()
        current.add(name to abbreviation)
        _customUnits.value = current
    }

    fun updateCustomUnit(index: Int, name: String, abbreviation: String) {
        val current = _customUnits.value.toMutableList()
        if (index in current.indices) {
            current[index] = name to abbreviation
            _customUnits.value = current
        }
    }
}

/**
 * D679 (W4): los renglones de un paquete al crear o guardar. Cada uno lleva `unlimited` (también `false`): así el SERVIDOR sabe
 * que esta app conoce el Ilimitado y no lo trata como un editor viejo. Un renglón Ilimitado va sin cantidad (la pone el SERVIDOR).
 */
internal fun renglonesDelPaquete(items: List<ArticlesViewModel.CreditPackItemInput>): JsonArray = buildJsonArray {
    items.filter { it.productId.isNotEmpty() }.forEach { item ->
        add(buildJsonObject {
            put("productId", item.productId)
            if (!item.unlimited) put("quantity", item.quantity)
            put("unlimited", item.unlimited)
        })
    }
}

/**
 * D679 (Codex android r1 #1): al editar, los renglones viajan SÓLO si la persona cambió alguno, como en el DASHBOARD. Si no, va
 * `null` y el SERVIDOR conserva los suyos: así un formulario abierto antes de que el panel volviera Ilimitado el paquete (o al
 * revés) no manda la marca vieja que leyó al abrir.
 */
internal fun renglonesSiCambiaron(
    leidos: List<CreditPackItem>?,
    actuales: List<ArticlesViewModel.CreditPackItemInput>,
): List<ArticlesViewModel.CreditPackItemInput>? =
    actuales.takeIf { it != leidos.orEmpty().map { r -> ArticlesViewModel.CreditPackItemInput(r.productId, r.quantity, r.unlimited) } }

/**
 * Lo que el SERVIDOR rechazaría de una opción de modificador (`CreateModifierSchema`: nombre, precio ≥ 0 en centavos), o `null`
 * si todas pasan. Se revisa antes del primer envío: un rechazo a la mitad dejaba el grupo guardado a medias, p. ej. con el
 * mínimo nuevo y sin la opción, y la caja ya no podía vender el producto (Codex r2 de D4). PURA.
 */
internal fun motivoDeOpcionInvalida(opciones: List<ArticlesViewModel.InlineModifier>): String? {
    val mala = opciones.filterNot { it.isDeleted }
        .firstOrNull { it.name.isBlank() || it.name.length > NOMBRE_DE_OPCION_MAX || it.price < 0 || !enCentavos(it.price) }
        ?: return null
    return when {
        mala.name.isBlank() -> "Ponle nombre a cada opción o quítala."
        mala.name.length > NOMBRE_DE_OPCION_MAX -> "El nombre de una opción puede tener máximo $NOMBRE_DE_OPCION_MAX letras."
        mala.price < 0 -> "El precio de «${mala.name.trim()}» no puede ser negativo."
        else -> "El precio de «${mala.name.trim()}» lleva máximo dos decimales."
    }
}

/**
 * Lo que el SERVIDOR rechazaría del grupo (`UpdateModifierGroupSchema`): nombre y máximo ≥ mínimo con selección múltiple. Se
 * revisa antes del primer envío porque las opciones se guardan antes que el grupo (Codex r4 de D4). PURA.
 */
internal fun motivoDeGrupoInvalido(nombre: String, multiple: Boolean, minimo: Int?, maximo: Int?): String? = when {
    nombre.isBlank() -> "Ponle nombre al grupo de modificadores."
    nombre.length > NOMBRE_DE_OPCION_MAX -> "El nombre del grupo puede tener máximo $NOMBRE_DE_OPCION_MAX letras."
    // Mínimo y máximo sólo viajan con selección múltiple (ver el PATCH de [ArticlesViewModel.updateModifierGroup]).
    multiple && minimo != null && minimo < 0 -> "El mínimo de selecciones no puede ser negativo."
    multiple && maximo != null && maximo < 1 -> "El máximo de selecciones debe ser al menos 1."
    multiple && minimo != null && maximo != null && maximo < minimo -> "El máximo de selecciones debe ser mayor o igual al mínimo."
    else -> null
}

/** El tope del SERVIDOR para el nombre de una opción y de un grupo (`menu.schema.ts`). */
private const val NOMBRE_DE_OPCION_MAX = 255

/** El método sin su interruptor (o al revés) armaría una mezcla que nadie eligió. */
private val INVENTARIO = mapOf("trackInventory" to setOf("inventoryMethod"), "inventoryMethod" to setOf("trackInventory"))

/** Al apagar «Permitir múltiples» el SERVIDOR ajusta el mínimo solo: cambiarlo manda también los dos números que se ven. */
private val REGLA_DEL_GRUPO = mapOf("allowMultiple" to setOf("minSelections", "maxSelections"))

/** Con una sola opción el mínimo no se ve: lo dice «Requerido», 1 o 0. Un 1 escondido seguiría exigiendo lo que ya es opcional. */
private val REGLA_DE_UNA_SOLA = mapOf("required" to setOf("minSelections"))

/** 15 no dice si es % o pesos: si otra persona cambió el tipo, el número solo quedaría con otro sentido (igual que el panel, hz:ca356e9f:D1). */
private val TIPO_Y_NUMERO = mapOf("type" to setOf("value"), "value" to setOf("type"))

/** Vaciarlos en la ficha los borra (`null` explícito). El SKU y la categoría no: la base los pide siempre. */
private val SE_PUEDEN_BORRAR = setOf("description", "gtin", "cost", "durationMinutes")

private val SEGUN_LA_FORMA_DE_VENTA = setOf("price", "cost", "unit")

/** Lo que `ProductDetailView` pinta con este producto, con las llaves del SERVIDOR. Vacío es `null`. PURA. */
private fun ArticleProduct.comoLaEnsenaLaFicha(): Map<String, JsonElement> {
    val rastrea = trackInventory == true
    val metodo = InventoryMethod.entries.firstOrNull { it.name == inventoryMethod } ?: InventoryMethod.QUANTITY
    return mapOf(
        "name" to JsonPrimitive(name),
        "description" to JsonPrimitive(description?.ifBlank { null }),
        "type" to JsonPrimitive(productType.name),
        "categoryId" to JsonPrimitive(categoryId),
        "sku" to JsonPrimitive(sku?.ifBlank { null }),
        "gtin" to JsonPrimitive(gtin?.ifBlank { null }),
        "price" to JsonPrimitive(price),
        "cost" to JsonPrimitive(cost),
        "active" to JsonPrimitive(active ?: true),
        "trackInventory" to JsonPrimitive(rastrea),
        "inventoryMethod" to if (rastrea) JsonPrimitive(metodo.name) else JsonNull,
        "unit" to JsonPrimitive(unit?.ifBlank { null } ?: MeasurementUnit.UNIT.name.takeIf { rastrea && metodo == InventoryMethod.QUANTITY }),
        "durationMinutes" to JsonPrimitive(durationMinutes),
    )
}

private fun ArticleCategory.comoLaEnsenaLaFicha(): Map<String, JsonElement> = mapOf(
    "name" to JsonPrimitive(name.trim()),
    "description" to JsonPrimitive(description?.trim()?.ifBlank { null }),
    "color" to JsonPrimitive(color?.ifBlank { null }),
)

private fun ModifierGroup.comoLaEnsenaLaFicha(): Map<String, JsonElement> = mapOf(
    "name" to JsonPrimitive(name.trim()),
    "required" to JsonPrimitive(required),
    "allowMultiple" to JsonPrimitive(allowMultiple),
    "minSelections" to JsonPrimitive(minSelections ?: if (required) 1 else 0),
    "maxSelections" to JsonPrimitive(maxSelections),
)

private fun ArticleModifier.comoLaEnsenaLaFicha(): Map<String, JsonElement> = mapOf(
    "name" to JsonPrimitive(name.trim()),
    "price" to JsonPrimitive(price ?: 0.0),
    "active" to JsonPrimitive(active ?: true),
)

private fun AdminCoupon.comoLaEnsenaLaFicha(): Map<String, JsonElement> = mapOf(
    "code" to JsonPrimitive(code.trim().uppercase()),
    "maxUses" to JsonPrimitive(maxUses),
    "maxUsesPerCustomer" to JsonPrimitive(maxUsesPerCustomer),
    "active" to JsonPrimitive(active ?: true),
)

private fun CreditPack.comoLaEnsenaLaFicha(): Map<String, JsonElement> = mapOf(
    "name" to JsonPrimitive(name.trim()),
    "description" to JsonPrimitive(description?.trim()?.ifBlank { null }),
    "price" to JsonPrimitive(price),
    "validityDays" to JsonPrimitive(validityDays),
    "maxPerCustomer" to JsonPrimitive(maxPerCustomer),
    "active" to JsonPrimitive(active ?: true),
)

/** Una cortesía siempre lleva 100, aunque se haya guardado con otro número. */
private fun fichaDelDescuento(
    name: String,
    type: DiscountType,
    value: Double,
    active: Boolean,
    requiresApproval: Boolean,
): Map<String, JsonElement> = mapOf(
    "name" to JsonPrimitive(name.trim()),
    "type" to JsonPrimitive(if (type == DiscountType.FIXED) "FIXED_AMOUNT" else type.name),
    "value" to JsonPrimitive(if (type == DiscountType.COMP) 100.0 else value),
    "active" to JsonPrimitive(active),
    "requiresApproval" to JsonPrimitive(requiresApproval),
)

/** El alcance con su selección: juntos, salvo que la selección no se vea (`null`). */
private fun alcanceDelDescuento(scope: DiscountScope, itemIds: List<String>?, categoryIds: List<String>?): Map<String, JsonElement> = buildJsonObject {
    put("scope", scope.name)
    if (scope == DiscountScope.ITEM && itemIds != null) putJsonArray("targetItemIds") { itemIds.forEach { add(it) } }
    if (scope == DiscountScope.CATEGORY && categoryIds != null) putJsonArray("targetCategoryIds") { categoryIds.forEach { add(it) } }
}

/**
 * Lo que viaja al guardar una ficha: lo que se ve distinto de como se abrió, más lo que ya mandó esta misma ficha ([enDuda]). Mandarla entera
 * regresaba lo que otra persona acababa de cambiar en el panel (hz:e8fc64b1:D7, hz:212e7ce1:D2). En lo que sí cambian las dos, gana la última
 * que guarda (founder, 5-nov: `avoqado-web-dashboard/src/pages/Promotions/paraGuardar.ts`).
 *
 * @param arrastra los datos que viajan con cada uno porque solos no dicen lo mismo. PURA.
 */
internal fun soloLoQueCambio(
    alAbrir: Map<String, JsonElement>,
    enPantalla: Map<String, JsonElement>,
    enDuda: Set<String>,
    arrastra: Map<String, Set<String>> = emptyMap(),
): Map<String, JsonElement> {
    val cambiaron = enPantalla.keys.filter { it in enDuda || enPantalla[it] != (alAbrir[it] ?: JsonNull) }
    val viajan = cambiaron + cambiaron.flatMap { arrastra[it].orEmpty() }
    return enPantalla.filterKeys { it in viajan }
}

private fun enCentavos(precio: Double): Boolean = kotlin.math.abs(precio * 100 - kotlin.math.round(precio * 100)) < 1e-6

/**
 * hz:5fad4f26:D7: lo que dice una sección cuya lista el SERVIDOR le negó al puesto ([ArticlesViewModel.listasNegadas]), en vez
 * de «No hay …» (sería mentira) y del aviso global. Si aun así puede crear, se lo dice. PURA.
 */
internal fun avisoDeListaNegada(seccion: ArticleSection, puedeCrear: Boolean): String {
    val (lasCosas, crear) = when (seccion) {
        ArticleSection.PRODUCTS -> "los productos" to "crear productos"
        ArticleSection.CATEGORIES -> "las categorías" to "crear categorías"
        ArticleSection.MODIFIERS -> "los modificadores" to "crear modificadores"
        ArticleSection.DISCOUNTS -> "los descuentos" to "crear descuentos"
        ArticleSection.COUPONS -> "los cupones" to "crear cupones"
        ArticleSection.CREDIT_PACKS -> "los paquetes de crédito" to "crear paquetes de crédito"
        ArticleSection.OPTIONS, ArticleSection.UNITS -> "esta lista" to "agregar"
    }
    return if (puedeCrear) "Tu puesto puede $crear pero no ver la lista." else "Tu puesto no puede ver $lasCosas."
}

/**
 * hz:5fad4f26:D7 (Codex r1): ¿un selector tiene su lista? Con el permiso de lectura que guardó el POS Y sin un «no» del
 * servidor para esas [listas] ([ArticlesViewModel.listasNegadas]): si el permiso guardado quedó viejo, el selector se porta
 * igual que sin permiso, con el mismo texto. PURA.
 */
internal fun selectorDisponible(permisoLocal: Boolean, negadas: Set<ArticleSection>, vararg listas: ArticleSection): Boolean =
    permisoLocal && listas.none { it in negadas }
