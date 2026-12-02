package com.avoqado.pos.orders.presentation

import com.avoqado.pos.pos.domain.etiquetaEnCocina
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.core.domain.refresh.Necesidad
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.orders.data.Lectura
import com.avoqado.pos.orders.data.OrdersRepository
import com.avoqado.pos.orders.data.lecturaDe
import com.avoqado.pos.orders.data.model.OrderSummary
import com.avoqado.pos.payment.domain.TextosDeCuentaSinRed
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.routing.RoutableItem
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Texto EXACTO cuando la comanda sí salió — vive aquí (no un literal repetido) para que
 * [OrdersScreen] pueda distinguir éxito de aviso sin arriesgarse a que los dos textos diverjan.
 */
internal const val MENSAJE_COMANDA_REIMPRESA = "Comanda reimpresa"

/**
 * «No lleva comanda» (10-nov): las fuentes (`Order.source`) de una venta hecha en el POS. Sólo éstas se reimprimen sin lo de
 * estaciones sin comanda; cualquier otra (Uber/Rappi, web, QR, SoftRestaurant, kiosco) o una que no se conozca, como hoy.
 */
internal val FUENTES_DEL_POS = setOf("AVOQADO_ANDROID", "AVOQADO_IOS", "TPV")

/** D6: las filas y el aviso que pinta «Pedidos». */
data class ListaDePedidos(val filas: List<OrderSummary>, val aviso: String?)

/**
 * D6 (hz:e255fb63:D6): sin red, las cuentas guardadas sólo contestan «Todos» o «Abiertas» sin búsqueda. Si las filas a la vista son las
 * guardadas ([copiaVistaA] sin lectura del servidor), la lista está SIN RED ([sinRed]; un servidor que contestó mal no lo es) y lo elegido
 * AHORA es otro filtro o hay texto, se pinta la lista vacía con su aviso, aunque la consulta de antes siga en vuelo, se haya unido a otra
 * o la compuerta se la salte. En cualquier otro caso, tal cual.
 */
internal fun listaQueSePinta(
    filas: List<OrderSummary>,
    aviso: String?,
    copiaVistaA: Long?,
    lecturaDelServidorEn: Long?,
    sinRed: Boolean,
    texto: String,
    filtro: String?,
): ListaDePedidos =
    if (copiaVistaA != null && lecturaDelServidorEn == null && sinRed &&
        lecturaDe(1, false, texto.takeIf { it.isNotBlank() }, filtro, hasMore = false) == Lectura.SUELTA
    ) {
        ListaDePedidos(emptyList(), TextosDeCuentaSinRed.BUSQUEDA_SIN_RED)
    } else {
        ListaDePedidos(filas, aviso)
    }

@HiltViewModel
class OrdersViewModel @Inject constructor(
    private val repository: OrdersRepository,
    refreshGateFactory: RefreshGateFactory,
    private val comandaDispatcher: ComandaDispatcher,
    private val secureStorage: SecureStorage,
    /** Para resolver la CATEGORÍA de cada producto al reimprimir — ver [reimprimirComanda]. */
    private val productsRepository: ProductsRepository,
    /**
     * D22: para volver a pedir el pedido que no abrió al volver la conexión. Hilt (y Guice en WINDOWS) siempre lo pasan; es
     * opcional sólo para las pruebas que no tratan de la red.
     */
    private val red: ConnectivityMonitor? = null,
) : ViewModel() {

    // MARK: - Refresco (spec estrategia-de-refresco)

    private val gate = refreshGateFactory.create(viewModelScope)

    private val _isManualRefreshing = MutableStateFlow(false)
    val isManualRefreshing: StateFlow<Boolean> = _isManualRefreshing.asStateFlow()

    // MARK: - Repository-backed State

    // Lo que se eligió (búsqueda y filtro). Van antes de [lista], que los lee al crearse.
    private val _searchText = MutableStateFlow("")
    val searchText: StateFlow<String> = _searchText.asStateFlow()

    private val _statusFilter = MutableStateFlow<String?>(null)
    val statusFilter: StateFlow<String?> = _statusFilter.asStateFlow()

    /**
     * D6 (hz:e255fb63:D6): lo que se pinta de la lista. Es la ÚNICA lectura de las filas y del aviso para la pantalla: pasa siempre por
     * [listaQueSePinta] con lo elegido AHORA, así las cuentas guardadas no se pintan bajo un filtro o una búsqueda que no contestan.
     */
    val lista: StateFlow<ListaDePedidos> = combine(
        repository.orders,
        repository.avisoDeLaLista,
        combine(repository.copiaVistaA, repository.lecturaDelServidorEn, repository.listaSinRed, ::Triple),
        combine(_searchText, _statusFilter, ::Pair),
    ) { filas, aviso, (copia, lectura, sinRed), (texto, filtro) -> listaQueSePinta(filas, aviso, copia, lectura, sinRed, texto, filtro) }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            listaQueSePinta(
                repository.orders.value, repository.avisoDeLaLista.value, repository.copiaVistaA.value,
                repository.lecturaDelServidorEn.value, repository.listaSinRed.value, _searchText.value, _statusFilter.value,
            ),
        )

    /**
     * D39 C1 (founder, «memoria propia»): la libreta del detalle. Pedidos usa la del repositorio; la cuenta del atajo encima de Cobrar pide
     * una propia con [usarLibretaPropia] antes de pintar, así no pisa a Pedidos (Codex v3-r2 #2). null = la de Pedidos.
     */
    private var libretaPropia: com.avoqado.pos.orders.data.OrdersRepository.LectorDeCuenta? = null
    fun usarLibretaPropia() { if (libretaPropia == null) libretaPropia = repository.lectorPropio() }

    private suspend fun cargarDetalle(orderId: String, silencioso: Boolean = false, reintento: Boolean = false) {
        val propia = libretaPropia
        if (propia != null) propia.loadOrderDetail(orderId, silencioso, reintento) else repository.loadOrderDetail(orderId, silencioso, reintento)
    }

    val selectedOrder: StateFlow<com.avoqado.pos.orders.data.model.OrderDetail?> get() = libretaPropia?.selectedOrder ?: repository.selectedOrder
    val isLoading = repository.isLoading
    val isLoadingMore = repository.isLoadingMore
    val isLoadingDetail: StateFlow<Boolean> get() = libretaPropia?.isLoadingDetail ?: repository.isLoadingDetail
    val errorMessage: StateFlow<String?> get() = libretaPropia?.errorMessage ?: repository.errorMessage
    val hasMore = repository.hasMore

    /** D12: hora de lo que se ve en la lista sin red (null = con red) y la cuenta de la copia que respalda el detalle. */
    val copiaVistaA = repository.copiaVistaA
    val detalleDeLaCopia: StateFlow<com.avoqado.pos.orders.data.CuentaGuardada?> get() = libretaPropia?.detalleDeLaCopia ?: repository.detalleDeLaCopia

    /**
     * D12 · frescura (Codex r5 #2, y Menor 3 de la re-revisión): a qué hora se leyó del SERVIDOR lo que se ve en la lista; null = la copia
     * sin red. Tras un 5xx que conserva las filas sigue siendo la hora de AQUELLA lectura buena (no la del intento fallido): «Cobrada en
     * <caja>» gana si la entrada CERRADA del registro es más nueva.
     */
    val lecturaDelServidorEn = repository.lecturaDelServidorEn

    /** Final fix (F3): el pedido que está SIN RED (la copia sólo cobra mientras lo esté: `copiaParaCobrar`). */
    val detalleSinRed: StateFlow<String?> get() = libretaPropia?.detalleSinRed ?: repository.detalleSinRed

    fun lecturaDe(page: Int, append: Boolean, search: String?, status: String?, hasMore: Boolean) =
        com.avoqado.pos.orders.data.lecturaDe(page, append, search, status, hasMore)

    // MARK: - Local State

    private val _selectedOrderId = MutableStateFlow<String?>(null)
    val selectedOrderId: StateFlow<String?> = _selectedOrderId.asStateFlow()

    // MARK: - Init

    /** El observador de la búsqueda ([observeSearch]): el relevo lo apaga para vaciar el texto sin que eso pida la lista. */
    private var observadorDeBusqueda: kotlinx.coroutines.Job? = null

    init {
        // La carga inicial la dispara la UI vía el gate (autoRefresh).
        observeSearch()
        observarLaSesion()
    }

    /**
     * Relevo de sesión (orders:read-all): en una PC compartida entra otra persona con su PIN. Lo de la anterior se vacía (búsqueda,
     * página, selección, lista y detalle), también si «Pedidos» se abre con un ViewModel nuevo después del cambio (la primera emisión
     * se lo dice al repositorio). El PIN no pide nada (Codex código r7: una recarga aquí podía guardar como pendiente una cuenta que
     * ya se pagó, y la del atajo «Usar puntos» pintaba pendientes bajo otro filtro): la lista se pide al ABRIR «Pedidos», y para que
     * esa petición salga aunque el reloj de la compuerta siga fresco o en espera tras un fallo de la sesión anterior, aquí se limpia.
     */
    private fun observarLaSesion() {
        viewModelScope.launch {
            var vista: Long? = null
            secureStorage.generacionDeSesion.collect { generacion ->
                repository.alCambiarLaSesion(generacion)
                val antes = vista
                vista = generacion
                if (antes == null || generacion <= antes) return@collect
                // La página en vuelo de la sesión anterior NO se corta (ni aquí ni en `refreshNow`): su respuesta pone la copia al
                // día y avisa los cierres, como sin relevo; no se pinta porque ya no es la consulta vigente.
                cargandoMas = null
                // Codex código r8 #1: vaciar la búsqueda NO pide nada (este modelo puede seguir vivo sin pantalla). El observador se
                // apaga antes (con lo que tuviera pendiente) y vuelve a arrancar limpio: su drop(1) descarta el texto vacío.
                observadorDeBusqueda?.cancel()
                _searchText.value = ""
                observeSearch()
                clearSelection()
                gate.invalidate()
                gate.resetCooldown()
            }
        }
    }

    // MARK: - Public Methods

    fun updateSearch(query: String) {
        _searchText.value = query
        if (query.isBlank()) verLoGuardadoSinRed()
    }

    fun setStatusFilter(status: String?) {
        _statusFilter.value = status
        // Otro filtro = otra identidad (spec §4.4): invalida el TTL y re-pide.
        invalidateAndRefresh()
        verLoGuardadoSinRed()
    }

    /**
     * D9 (hz:e255fb63:D9): lo dispara SÓLO un toque de la persona (nunca un observador: los modelos de pantallas anteriores siguen vivos
     * tras cambiar de usuario, y el relevo vacía la búsqueda por el campo, no por [updateSearch]). Con la lista sin red, si lo elegido
     * AHORA lo contestan las guardadas («Todos» o «Abiertas» sin texto), se enseñan sin pedir nada.
     */
    private fun verLoGuardadoSinRed() {
        if (!repository.listaEsperaLaRed) return
        if (lecturaDe(1, false, _searchText.value.takeIf { it.isNotBlank() }, _statusFilter.value, hasMore = false) == Lectura.SUELTA) return
        viewModelScope.launch { repository.ensenarLoGuardadoSinRed() }
    }

    /** Final fix ronda 2 (R2-3): el «Cargar más» en vuelo; una lectura nueva de la página 1 lo corta. */
    private var cargandoMas: kotlinx.coroutines.Job? = null

    /** Contrato §4.2: sin launch interno; el gate decide y sella el reloj. */
    suspend fun refreshNow(): Result<Unit> {
        cargandoMas?.cancel() // R2-3: otra búsqueda, filtro o recarga: la página vieja ya no es de lo que se ve
        return repository.loadOrders(
            page = 1,
            search = _searchText.value.takeIf { it.isNotBlank() },
            status = _statusFilter.value,
            append = false,
        )
    }

    // Pantalla de solo lectura: sin borradores que proteger (spec §4.5).
    fun autoRefresh() {
        viewModelScope.launch {
            gate.run(workInProgress = { false }, manual = false, block = ::refreshNow)
        }
    }

    fun manualRefresh() {
        viewModelScope.launch {
            _isManualRefreshing.value = true
            try {
                gate.run(workInProgress = { false }, manual = true, block = ::refreshNow)
            } finally {
                _isManualRefreshing.value = false
            }
        }
    }

    /** Búsqueda o filtro nuevos = identidad nueva: invalida el TTL y re-pide. */
    fun invalidateAndRefresh() {
        gate.invalidate()
        viewModelScope.launch {
            gate.run(workInProgress = { false }, manual = false, block = ::refreshNow)
        }
    }

    fun loadMore() {
        val currentPage = repository.currentPage.value
        val hasMore = repository.hasMore.value
        if (!hasMore || repository.isLoadingMore.value) return

        cargandoMas = viewModelScope.launch {
            repository.loadOrders(
                page = currentPage + 1,
                search = _searchText.value.takeIf { it.isNotBlank() },
                status = _statusFilter.value,
                append = true,
            )
        }
    }

    fun selectOrder(orderId: String) {
        _selectedOrderId.value = orderId
        // 🔴 Ya NO se borra el mensaje aquí. Era un parche para que el aviso de un pedido no se
        // arrastrara al siguiente, y ahora eso lo garantiza el propio `mensajeDeReimpresion`,
        // que filtra por id. Borrarlo además PERDÍA información: el cajero que abre otro pedido
        // y vuelve ya no encontraba el resultado de su reimpresión.
        viewModelScope.launch {
            cargarDetalle(orderId)
        }
    }

    /** Actualiza el pedido a la vista sin desmontarlo: quitarlo borraba su aviso y cortaba sus peticiones. */
    fun refrescarDetalle(orderId: String) {
        viewModelScope.launch { cargarDetalle(orderId, silencioso = true) }
    }

    fun clearSelection() {
        _selectedOrderId.value = null
        _mensajeDeReimpresion.value = null
        libretaPropia?.clearSelectedOrder() ?: repository.clearSelectedOrder()
    }

    // MARK: - Reimpresión de comanda (mostrador, Task 6)

    private val venueId: String? get() = secureStorage.venueId

    private val _isReimprimiendoComanda = MutableStateFlow(false)
    val isReimprimiendoComanda: StateFlow<Boolean> = _isReimprimiendoComanda.asStateFlow()

    /**
     * El resultado de reimprimir pertenece a UN pedido concreto.
     *
     * 🔴 En tablet, el cajero puede seleccionar otro pedido mientras una reimpresión sigue en
     * vuelo. Publicando el texto a secas, el pedido B mostraba «Comanda reimpresa» — de una
     * reimpresión que fue del pedido A y que B nunca pidió (P1 #9 de la auditoría de Codex,
     * 2026-09-07). Atarlo al id no PIERDE el mensaje: reaparece si vuelve a ese pedido.
     */
    private data class MensajeDeReimpresion(val orderId: String, val texto: String)

    private val _mensajeDeReimpresion = MutableStateFlow<MensajeDeReimpresion?>(null)
    val mensajeDeReimpresion: StateFlow<String?> =
        combine(_mensajeDeReimpresion, _selectedOrderId) { mensaje, seleccionado ->
            mensaje?.takeIf { it.orderId == seleccionado }?.texto
        }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * El botón «Volver a imprimir» sólo existía en Mesas ([com.avoqado.pos.tables.presentation.TableOrderViewModel.reprintComandas]).
     * En mostrador — el caso real que abrió esta tarea— una comanda que no sale deja al cajero
     * sin nada que tocar más que gritarle el pedido a cocina. Rearma la comanda desde la orden
     * YA cobrada y la manda por el MISMO [ComandaDispatcher] que usa el cobro, marcada
     * `REIMPRESIÓN` para que cocina no la confunda con un pedido nuevo.
     *
     * 🔴 El resultado se MIRA, nunca se asume: cantar éxito sin haber impreso nada es
     * exactamente el bug ya medido en este repo (T3: ~10s esperando una impresora inalcanzable
     * y aun así paloma verde). [mensajeDeEstado] sólo dice "reimpresa" cuando el despachador
     * confirma [EstadoDeComanda.Salio].
     */
    fun reimprimirComanda(orderId: String) {
        if (_isReimprimiendoComanda.value) return
        val order = selectedOrder.value?.takeIf { it.id == orderId }
        if (order == null) {
            _mensajeDeReimpresion.value = MensajeDeReimpresion(orderId, "No se encontró el pedido para reimprimir")
            return
        }

        // Mismo filtro que TableOrderViewModel.reprintComandas: sólo lo que es un PRODUCTO
        // real va a cocina — un cargo o un importe libre sin productId no tiene nada que
        // preparar.
        // 🔴 La CATEGORÍA decide a qué estación va cada producto. `OrderDetailItem` no la trae
        // (el servidor no la manda en el detalle), y dejarla en `null` hacía que el ruteo por
        // categoría no aplicara: un café que se imprime en Barra se iba a Cocina, la estación
        // por defecto — en silencio (P1 #8 de la auditoría de Codex, 2026-09-07). Se resuelve
        // del catálogo local por `productId`, que es EXACTAMENTE de donde la saca el carrito
        // (`CartViewModel`), así que reimprimir rutea igual que imprimió la primera vez.
        val categoriaPorProducto = productsRepository.products.value.associate { it.id to it.categoryId }

        val lineas = order.items
            ?.filter { it.productId != null }
            ?.map { item ->
                RoutableItem(
                    orderItemId = item.id,
                    productId = item.productId,
                    categoryId = item.productId?.let { categoriaPorProducto[it] },
                    productName = item.productName.ifBlank { "Artículo" },
                    quantity = item.quantity,
                    // D40 (Codex r1 #1): reimprimir desde Pedidos conserva la nota de cada parte.
                    modifiers = item.modifiers?.map { modifier -> etiquetaEnCocina(modifier.name, modifier.notes) } ?: emptyList(),
                    notes = item.notes,
                )
            }
            ?: emptyList()

        if (lineas.isEmpty()) {
            _mensajeDeReimpresion.value = MensajeDeReimpresion(orderId, "No hay artículos para reimprimir en este pedido")
            return
        }

        viewModelScope.launch {
            _isReimprimiendoComanda.value = true
            try {
                val estado = comandaDispatcher.dispatch(
                    venueId = venueId,
                    lines = lineas,
                    orderNumber = order.orderNumber,
                    orderType = "REIMPRESIÓN",
                    orderId = order.id,
                    // «No lleva comanda»: SÓLO una venta del POS. Uber/Rappi, la web o una fuente desconocida, como hoy.
                    omitirSinComanda = order.source?.let { it in FUENTES_DEL_POS } == true,
                )
                _mensajeDeReimpresion.value = MensajeDeReimpresion(orderId, mensajeDeEstado(estado))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // 🔴 Sin este catch, una excepción de `dispatch` (lectura de config, bind de la impresora) no tenía
                // quién la atrapara en este `launch` y cerraba la app. Se DICE como cualquier comanda que no salió.
                Log.e("OrdersViewModel", "❌ La reimpresión del pedido ${order.orderNumber} reventó: ${e.message}", e)
                _mensajeDeReimpresion.value = MensajeDeReimpresion(
                    orderId,
                    mensajeDeEstado(EstadoDeComanda.NoSalio(listOf("Cocina"), e.message, order.orderNumber)),
                )
            } finally {
                _isReimprimiendoComanda.value = false
            }
        }
    }

    /** [EstadoDeComanda.Insistiendo] nunca llega aquí: [ComandaDispatcher.dispatch] sólo lo
     *  reporta por el callback `alCambiarEstado` mientras insiste — lo que DEVUELVE es
     *  siempre [EstadoDeComanda.Salio] o [EstadoDeComanda.NoSalio] (o `null` sin renglones). */
    private fun mensajeDeEstado(estado: EstadoDeComanda?): String = when (estado) {
        is EstadoDeComanda.NoSalio ->
            "No salió la comanda de: ${estado.estaciones.joinToString(", ")} · " +
                (estado.causa ?: "La impresora no respondió.")
        is EstadoDeComanda.SinComanda -> EstadoDeComanda.SinComanda.MENSAJE
        else -> MENSAJE_COMANDA_REIMPRESA
    }

    // MARK: - Grouping

    fun groupOrdersByDate(orders: List<OrderSummary>): List<Pair<String, List<OrderSummary>>> {
        return orders.groupBy { it.dateGroup }
            .toList()
            .sortedByDescending { (_, items) ->
                // Sort by first item's createdAt to maintain chronological order
                items.firstOrNull()?.createdAt ?: ""
            }
    }

    // MARK: - Private

    /**
     * D22 (9-nov, SAMSUNG del Alien): sin red, el pedido que se tocó no abre y dice «Sin conexión…». Mientras «Pedidos» se ve
     * (la pantalla corre esto y lo corta al cerrarse), si el pedido seleccionado no abrió por falta de red y el aparato tiene
     * red, se vuelve a pedir: enseguida y luego a los 5, 10, 20 y cada 30 s mientras siga sin red. Es un ESTADO, no un aviso
     * de «volvió»: ningún orden de eventos lo pierde (Codex r1 #2). Un 404 o un servidor que contestó mal no se repiten
     * solos: dicen lo suyo y queda «Reintentar» (Codex r2 #2: sólo se promete reabrir lo que no abrió por falta de red).
     */
    suspend fun reabrirAlVolverLaRed() {
        val red = red ?: return
        combine(red.isConnected, _selectedOrderId, detalleSinRed) { conRed, id, sinRed ->
            id.takeIf { conRed && it == sinRed }
        }.distinctUntilChanged().collectLatest { id ->
            if (id == null) return@collectLatest
            var intentos = 0
            while (true) {
                delay(Necesidad.esperaTras(intentos++))
                // Dentro de este bloque: una sola consulta a la vez, y otra selección, irse la red o cerrar «Pedidos» la
                // cortan con su llamada; como es un reintento, lo que se veía se queda (Codex r2 #3, r3 #2 y #3).
                // Relevo de sesión: si lo que la corta es que entró otra persona, la consulta sigue: su respuesta pone la copia al
                // día (no se pinta). Por eso corre aparte y se corta a mano.
                val sesion = secureStorage.generacion
                val intento = viewModelScope.launch { cargarDetalle(id, reintento = true) }
                try {
                    intento.join()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    if (secureStorage.generacion == sesion) withContext(NonCancellable) { intento.cancelAndJoin() }
                    throw e
                }
            }
        }
    }

    /**
     * D12 (Codex r3 H4): mientras «Pedidos» se ve, al irse la red DE VERDAD se usa la copia vigente sin otra consulta
     * ([OrdersRepository.alPerderLaRed]). El detalle se reabre al volver la red en [reabrirAlVolverLaRed].
     * Final fix (F3, Codex #4 = I-1): de verdad = el aparato sin red, o nadie contesta la salud ([ConnectivityMonitor.nadieContesta]).
     * `isServerReachable` solo no basta: cualquier 5xx de cualquier pantalla la apaga, y un servidor que contesta (aunque sea mal) no es
     * «Sin conexión» ni habilita el cobro desde la copia. Se miran las DOS banderas por separado: tras un 5xx, irse el WiFi sí cuenta. Si
     * la bandera vuelve mientras se pregunta, la pregunta se corta. Ronda 2 (R2-2): «nadie contesta» es también un estado del monitor
     * ([ConnectivityMonitor.sinRespuesta]) que cada ping vuelve a decidir: tras un 5xx, si el módem pierde internet sin que se caiga el
     * WiFi, ninguna bandera cambia, pero el ping que se queda sin respuesta sí, y basta.
     * T12b: y la LISTA que se quedó sin red (la copia, «como estaba» o la búsqueda sin red) se vuelve a pedir al volver: su aviso se
     * va con la respuesta. El tiempo de espera tras fallos se reinicia (spec de refresco §4.3 inv. 4). Un servidor que contestó mal
     * no se repite solo (como el detalle, D22).
     */
    suspend fun copiaAlPerderLaRed() {
        val red = red ?: return
        combine(red.isConnected, red.isServerReachable, red.sinRespuesta) { conectado, alcanzable, sinRespuesta ->
            Triple(conectado, alcanzable, sinRespuesta)
        }
            .distinctUntilChanged()
            .collectLatest { (conectado, alcanzable, sinRespuesta) ->
                when {
                    !conectado -> alPerderLaRed()
                    !alcanzable -> if (sinRespuesta || red.nadieContesta()) alPerderLaRed()
                    repository.listaEsperaLaRed -> {
                        gate.resetCooldown()
                        invalidateAndRefresh()
                    }
                }
            }
    }

    /** Con libreta propia sólo se respalda SU detalle (la lista es de Pedidos). */
    private suspend fun alPerderLaRed() {
        val propia = libretaPropia
        if (propia == null) repository.alPerderLaRed() else secureStorage.venueId?.let { propia.alPerderLaRed(it) }
    }

    @OptIn(FlowPreview::class)
    private fun observeSearch() {
        observadorDeBusqueda = viewModelScope.launch {
            _searchText
                // drop(1) ANTES del debounce: la emisión inicial cruda no es una
                // búsqueda del usuario (la lección del fix de Transacciones — con
                // el orden invertido, teclear en los primeros 400 ms perdía la
                // primera búsqueda).
                .drop(1)
                .debounce(400)
                .distinctUntilChanged()
                .collect { invalidateAndRefresh() }
        }
    }
}
