package com.avoqado.pos.orders.presentation

import com.avoqado.pos.pos.domain.etiquetaEnCocina
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.orders.data.model.OrderDetail
import com.avoqado.pos.orders.data.model.OrderPaymentInfo
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.presentation.sinImpresoraDeCocina
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.transactions.data.TransactionRepository
import com.avoqado.pos.transactions.data.model.ResultadoDeReimpresion
import com.avoqado.pos.transactions.data.model.TonoDelAviso
import com.avoqado.pos.transactions.presentation.imprimirTicketDelCobro
import com.avoqado.pos.core.data.network.ClaseDeFallo
import com.avoqado.pos.core.data.sync.AvisosDeVentasSubidas
import com.avoqado.pos.core.domain.refresh.Necesidad
import com.avoqado.pos.core.domain.refresh.RecargaSola
import com.avoqado.pos.core.domain.refresh.RelojDeRecarga
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.domain.refresh.RefreshOutcome
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.core.util.aCentavos
import com.avoqado.pos.orders.data.Lectura
import com.avoqado.pos.orders.data.OrdersRepository
import com.avoqado.pos.orders.data.lecturaDe
import com.avoqado.pos.orders.data.model.OrderSummary
import com.avoqado.pos.payment.data.fuentesDePlataforma
import com.avoqado.pos.tables.presentation.EN_EL_LOCAL
import com.avoqado.pos.payment.domain.TextosDeCuentaSinRed
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.routing.RoutableItem
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/**
 * Texto EXACTO cuando la comanda sí salió — vive aquí (no un literal repetido) para que
 * [OrdersScreen] pueda distinguir éxito de aviso sin arriesgarse a que los dos textos diverjan.
 */
internal const val MENSAJE_COMANDA_REIMPRESA = "Comanda reimpresa"

/** hz:06263b22:D1: el ticket lo da el servidor; sin red no se imprime nada a medias (ámbar, no rojo). */
internal const val TICKET_SIN_RED = "Sin conexión: el ticket se trae del servidor. Inténtalo cuando vuelva la red."
/**
 * Los puestos con `payments:read` de fábrica en el SERVIDOR: los 9, porque `orders:read` (el de Pedidos) lo implica
 * (`permissions.ts`, dependencias). Es el respaldo si el aparato aún no trae su lista de permisos.
 */
internal val PUESTOS_CON_PAYMENTS_READ =
    setOf("WAITER", "VIEWER", "HOST", "KITCHEN", "CASHIER", "MANAGER", "ADMIN", "OWNER", "SUPERADMIN")
internal const val TICKET_DE_OTRA_VENTA = "Este cobro ya es de otra cuenta. Cierra y vuelve a abrir la cuenta."
internal const val TICKET_DE_LA_VENTA_SIN_RESPUESTA = "No se pudo traer el ticket de la venta. Revisa la conexión e inténtalo de nuevo."
internal const val TICKET_NO_DISPONIBLE = "No se pudo traer el ticket de este cobro. Inténtalo de nuevo."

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
    /**
     * hz:06263b22:D1 «Imprimir ticket» (founder, 3-dic): la reimpresión de Ventas, por cobro. Hilt y el inyector de WINDOWS
     * siempre los pasan; son opcionales sólo para las pruebas viejas que construyen este ViewModel por posición. Sin ellos no
     * se ofrece el ticket y «Reimprimir comanda» se ve como antes.
     */
    private val transactionRepository: TransactionRepository? = null,
    private val printerService: PrinterService? = null,
    private val printConfigRepository: PrintConfigRepository? = null,
    private val roleManager: RoleManager? = null,
    /** hz:d97109a2:D2: la lectura con que se arma el ticket de toda la venta, la misma del ticket final del cobro. */
    private val cuentas: com.avoqado.pos.tables.data.TableServiceRepository? = null,
    /** hz:6745134d:D2: lo de la cola que el servidor ya confirmó, por sucursal. Ver [recargarSolaMientrasSeVe]. */
    private val avisosDeVentas: AvisosDeVentasSubidas = AvisosDeVentasSubidas(),
    private val reloj: RelojDeRecarga = RelojDeRecarga(),
) : ViewModel() {

    /** hz:15ec4b14:D20: cómo se llama aquí lo que se agenda: «cita», o «reserva» en un restaurante. */
    val cosa: String get() = com.avoqado.pos.reservations.domain.cosaQueSeReserva(secureStorage.venueType)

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

    private suspend fun cargarDetalle(orderId: String, silencioso: Boolean = false, reintento: Boolean = false): com.avoqado.pos.orders.data.model.OrderDetail? {
        val propia = libretaPropia
        val alPedir = secureStorage.venueId?.let { cuentas?.alPedirLaCuenta(it) }
        return (if (propia != null) propia.loadOrderDetail(orderId, silencioso, reintento) else repository.loadOrderDetail(orderId, silencioso, reintento))
            ?.also { if (it == selectedOrder.value) ultimaLectura = it to alPedir } // una respuesta atrasada de otra cuenta no es la que se ve
    }

    /** hz:0dc01bdd:D1: el último detalle que contestó el SERVIDOR y cómo iba la cola al pedirlo: qué tipo elegido aquí ya trae. */
    private var ultimaLectura: Pair<com.avoqado.pos.orders.data.model.OrderDetail, com.avoqado.pos.core.data.sync.AlPedirLaCuenta?>? = null

    val selectedOrder: StateFlow<com.avoqado.pos.orders.data.model.OrderDetail?> get() = libretaPropia?.selectedOrder ?: repository.selectedOrder
    val isLoading = repository.isLoading
    val isLoadingMore = repository.isLoadingMore
    val falloAlCargarMas = repository.falloAlCargarMas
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

    init {
        // La carga inicial la dispara la UI vía el gate (autoRefresh).
        observeSearch()
    }

    // MARK: - Public Methods

    fun updateSearch(query: String) {
        _searchText.value = query
        if (query.isBlank()) verLoGuardadoSinRed()
    }

    /** [porLaPersona]: la cajera tocó el filtro (no el regreso a «Todos» al reabrir la pantalla): ver [invalidateAndRefresh]. */
    fun setStatusFilter(status: String?, porLaPersona: Boolean = false) {
        _statusFilter.value = status
        // Otro filtro = otra identidad (spec §4.4): invalida el TTL y re-pide.
        invalidateAndRefresh(porLaPersona)
        verLoGuardadoSinRed()
    }

    /**
     * D9 (hz:e255fb63:D9): al tocar la persona «Todos» o «Abiertas», o al borrar el texto, con la lista sin red: si lo elegido AHORA lo
     * contestan las guardadas, se enseñan sin pedir nada (la compuerta, en su espera tras un fallo, se saltaría la consulta).
     */
    private fun verLoGuardadoSinRed() {
        if (!repository.listaEsperaLaRed) return
        if (lecturaDe(1, false, _searchText.value.takeIf { it.isNotBlank() }, _statusFilter.value, hasMore = false) == Lectura.SUELTA) return
        viewModelScope.launch { repository.ensenarLoGuardadoSinRed() }
    }

    /** El «Cargar más» de la lista a la vista. Una lectura nueva de la página 1 lo suelta, sin cortarlo (hz:6745134d:D3). */
    private var cargandoMas: kotlinx.coroutines.Job? = null

    /** Contrato §4.2: sin launch interno; el gate decide y sella el reloj. */
    suspend fun refreshNow(): Result<Unit> = cargarPrimeraPagina(sola = false)

    /** hz:6745134d:D2: si a la lista le falta algo que subió de la cola (el mismo mecanismo de Ventas, D22). */
    private val necesidad = MutableStateFlow(Necesidad())
    private var lecturas = 0
    private val enCurso = MutableStateFlow(0) // lecturas de la página 1 en camino, de la persona o sola
    private var recargaSola: kotlinx.coroutines.Job? = null

    private fun avisosDe(sucursal: String): Long = avisosDeVentas.conCuentas.value[sucursal] ?: 0L

    /**
     * Toda carga de la página 1. La instantánea se toma ANTES de consultar: lo que sube durante la carga sigue pendiente. Sólo la carga
     * [sola] insiste tras un fallo: una que pidió la persona y que el servidor contestó mal no se repite (como el detalle, D22). Si otra
     * lectura salió después, la respuesta de ésta se descarta sin pintarse (`consultaVigente`) y no cuenta como vista.
     */
    private suspend fun cargarPrimeraPagina(sola: Boolean): Result<Unit> {
        // Un «Cargar más» ya en camino no se corta: el repositorio no lo pinta (`consultaVigente`, R2-3) y sí guarda lo que trae, p. ej.
        // que otra caja ya cobró una cuenta (hz:6745134d:D3). Se suelta para que no detenga el «Cargar más» de la lista nueva.
        cargandoMas = null
        val sucursal = secureStorage.venueId.orEmpty()
        val inst = necesidad.value.instantanea(sucursal, avisosDe(sucursal))
        // Lo que suba desde la primera lectura cuenta aunque ella falle (una sucursal nunca cargada no pide nada).
        necesidad.update { if (sucursal in it.avisosAtendidos) it else it.alTerminarBien(inst) }
        val lectura = ++lecturas
        enCurso.update { it + 1 }
        val texto = _searchText.value
        val filtro = _statusFilter.value
        val resultado = try {
            repository.loadOrders(
                page = 1,
                search = texto.takeIf { it.isNotBlank() },
                status = filtro,
                append = false,
                enFondo = sola,
            )
        } finally {
            enCurso.update { it - 1 }
        }
        if (lectura != lecturas) return resultado
        val error = resultado.exceptionOrNull()
        // hz:6745134d:D3: falló la de antes y ya se eligió otra cosa. Si lo elegido lo contestan las guardadas, se enseñan ya, sin esperar
        // a que también se agote su consulta (con el servidor colgado eran ~30 s más con el aviso del otro filtro).
        if (error != null && (texto != _searchText.value || filtro != _statusFilter.value)) verLoGuardadoSinRed()
        necesidad.update {
            when {
                error == null -> it.alTerminarBien(inst)
                sola -> it.alFallar(inst, ClaseDeFallo.de(error), reloj.ahora(), avisosAhora = avisosDe(sucursal))
                else -> it
            }
        }
        return resultado
    }

    /**
     * hz:6745134d:D2: mientras Cuentas se ve, la lista se vuelve a leer cuando el servidor confirma algo vendido sin red. Al volver la
     * conexión [copiaAlPerderLaRed] la lee ANTES de que las colas suban, y la venta no salía hasta jalarla. Corre fuera del gate: nadie se
     * une a ella, y otra búsqueda o filtro le gana (`consultaVigente` del repositorio). Siempre espera su turno: no sale con otra
     * lectura en camino (la de la persona, p. ej. mientras el gerente pone su PIN, u otra recarga) ni con un «Cargar más» pedido. Ya en
     * otra página no se mueve sola: le quitaría las filas a quien las está leyendo. Un «Cargar más» durante ella la espera ([loadMore]).
     */
    suspend fun recargarSolaMientrasSeVe() {
        necesidad.update { it.alVolverAVerse() }
        RecargaSola.atender(
            necesidad = necesidad,
            avisos = avisosDeVentas.conCuentas,
            conRed = red?.isConnected ?: MutableStateFlow(true),
            otras = combine(repository.currentPage, repository.isLoadingMore, enCurso, ::Triple),
            sucursal = { secureStorage.venueId },
            ocupada = { enCurso.value > 0 || cargandoMas?.isActive == true },
            puedeSola = { repository.currentPage.value <= 1 },
            reloj = reloj,
            recargar = {
                gate.resetCooldown()
                // En viewModelScope: tapar la pantalla corta la espera, no la lectura (a medias dejaría «cargando» prendido).
                viewModelScope.launch { cargarPrimeraPagina(sola = true) }.also { recargaSola = it }.join()
            },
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

    /**
     * Búsqueda o filtro nuevos = identidad nueva: invalida el TTL y re-pide.
     * hz:85cc037f:D2: el toque de la persona ([porLaPersona]) es manual (spec §4.3 inv. 5): tras un error del servidor no espera la
     * compuerta. Con la lista ya sin red sí la espera, como siempre: lo contestan las guardadas ([verLoGuardadoSinRed]). Si la red se
     * fue sin que la lista lo sepa (Codex r1 #2), sale una petición que falla y enseña lo guardado: lo mismo que deslizar para
     * actualizar. No se mira la bandera del WiFi: en WINDOWS va atrasada hasta 5 s y saltaría el toque con red (Codex r2).
     */
    fun invalidateAndRefresh(porLaPersona: Boolean = false) {
        gate.invalidate()
        val manual = porLaPersona && !repository.listaEsperaLaRed
        viewModelScope.launch {
            repository.quitarLasDeOtraConsulta(_searchText.value, _statusFilter.value)
            val salida = gate.run(workInProgress = { false }, manual = manual, block = ::refreshNow)
            if (salida == RefreshOutcome.SkippedCooldown) {
                repository.noSePidio()
                verLoGuardadoSinRed() // la red se pudo ir entre lo que se eligió y esto (los 400 ms de la búsqueda, Codex r8)
            }
        }
    }

    fun loadMore() {
        if (!repository.hasMore.value || repository.isLoadingMore.value || cargandoMas?.isActive == true) return

        cargandoMas = viewModelScope.launch {
            recargaSola?.join() // la página 1 que viene en camino reemplaza la lista: la 2 se pide encima de ella, no antes
            if (!repository.hasMore.value) return@launch
            repository.loadOrders(
                page = repository.currentPage.value + 1,
                search = _searchText.value.takeIf { it.isNotBlank() },
                status = _statusFilter.value,
                append = true,
            )
        }
    }

    fun selectOrder(orderId: String) {
        _selectedOrderId.value = orderId
        filaAlAbrir = repository.orders.value.firstOrNull { it.id == orderId } ?: filaAlAbrir?.takeIf { it.id == orderId } // «Reintentar» con otro filtro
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
        _avisoDelTicket.value = null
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
            _mensajeDeReimpresion.value = MensajeDeReimpresion(orderId, "No se encontró la cuenta para reimprimir")
            return
        }
        // hz:a5bfc2b4:D1: el botón ya no está; esto cubre el toque que venía de antes de que llegara el detalle nuevo.
        if (order.retenidaHastaLlegada == true) return

        // Insiste ~1 min con la impresora apagada: si en eso entra otra persona y esta pantalla se cierra, la hoja sale igual, como la de un
        // pedido en línea (hz:7f6c365e:D4).
        viewModelScope.launch { withContext(NonCancellable) {
            _isReimprimiendoComanda.value = true
            // El «Comanda reimpresa» de la vez anterior no se queda mientras se manda otra; el «No salió» de OTRA cuenta sí (r3 #1).
            _mensajeDeReimpresion.update { it?.takeIf { aviso -> aviso.orderId != orderId } }
            try {
                // hz:4e5813dd:D2 (auditoría r1 #1): la app de reparto pudo retirar algo con este pedido ya abierto en la caja. Se relee antes de
                // mandarlo a cocina, y la pantalla queda al día. Se imprime lo que CONTESTÓ el servidor, no lo que quedó en pantalla: la cajera pudo
                // salir del pedido mientras tanto (r2 #1). Si no contesta (sin red, error o más de 5 s), sale con lo que se veía.
                val alDia = if (order.source in fuentesDePlataforma) {
                    withTimeoutOrNull(5_000L) { cargarDetalle(orderId, silencioso = true) } ?: order
                } else {
                    order
                }
                val lineas = lineasParaCocina(alDia)
                if (lineas.isEmpty()) {
                    _mensajeDeReimpresion.value = MensajeDeReimpresion(orderId, "No hay productos para reimprimir en esta cuenta")
                    return@withContext
                }
                // hz:0dc01bdd:D1: el que se eligió en este aparato puede no venir en la cuenta que ve Cuentas, aunque ya haya subido.
                val tipo = venueId?.let { cuentas?.tipoElegidoAqui(it, order.id, ultimaLectura?.takeIf { leida -> leida.first == alDia }?.second) }?.let { alDia.copy(type = it).orderType?.label } ?: tipoElegidoEnElPos(alDia)
                // hz:15ec4b14:D25: con la misma lectura, la nota de la cuenta. En una cancelada, ese texto es «Cancelada: …».
                val sucursal = venueId
                val alPedir = ultimaLectura?.takeIf { it.first == alDia }?.second
                val nota = when {
                    alDia.status == "CANCELLED" -> null
                    sucursal == null || cuentas == null -> alDia.specialRequests
                    order.source in fuentesDePlataforma -> cuentas.notaDeLaCuenta(sucursal, order.id, alDia.specialRequests, alPedir) // se acaba de releer
                    // El detalle pudo quedarse abierto mientras el MESERO la cambiaba.
                    else -> cuentas.notaAhora(sucursal, order.id, alDia.specialRequests, alPedir)
                }
                val estado = comandaDispatcher.dispatch(
                    venueId = venueId,
                    lines = lineas,
                    orderNumber = order.orderNumber,
                    orderType = listOfNotNull(tipo?.takeIf { it != EN_EL_LOCAL }, "REIMPRESIÓN").joinToString(" · "),
                    orderId = order.id,
                    // «No lleva comanda»: SÓLO una venta del POS. Uber/Rappi, la web o una fuente desconocida, como hoy.
                    omitirSinComanda = order.source?.let { it in FUENTES_DEL_POS } == true,
                    encabezado = com.avoqado.pos.core.domain.printing.lineasDeNota(nota).ifEmpty { null },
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
        } }
    }

    /** hz:0dc01bdd:D1: la fila de la venta abierta, como estaba al abrirla: sólo ella dice si es de vales, y otro filtro la quita de la lista. */
    private var filaAlAbrir: OrderSummary? = null

    /**
     * hz:0dc01bdd:D1: el tipo, sólo si alguien lo eligió. TAKEOUT es lo que el SERVIDOR pone solo en una venta con vales de área y en las de la
     * terminal (hz:0dc01bdd:D2), que comparten `source` con las mesas del POS: vale en una mesa, o en una venta del POS que se sabe sin vales. La de
     * «Usar puntos» ([libretaPropia]) no está en la lista y nunca los trae: no se pueden pagar después.
     */
    private fun tipoElegidoEnElPos(order: com.avoqado.pos.orders.data.model.OrderDetail): String? = order.orderType?.label?.takeIf {
        order.source in FUENTES_DEL_POS && (order.type != "TAKEOUT" ||
            if (order.source == "TPV") order.esDeMesa == true
            else libretaPropia != null || filaAlAbrir?.let { it.id == order.id && it.esDeVales != true } == true)
    }

    /** Lo que «Reimprimir comanda» manda a cocina. */
    private fun lineasParaCocina(order: com.avoqado.pos.orders.data.model.OrderDetail): List<RoutableItem> {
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

        return order.items
            // hz:4e5813dd:D2: lo que la app de reparto retiró ya no se prepara.
            ?.filter { it.productId != null && it.retirado != true }
            ?.map { item ->
                RoutableItem(
                    orderItemId = item.id,
                    productId = item.productId,
                    categoryId = item.productId?.let { categoriaPorProducto[it] },
                    productName = item.productName.ifBlank { "Producto" },
                    quantity = item.quantity,
                    // D40 (Codex r1 #1): reimprimir desde Pedidos conserva la nota de cada parte.
                    modifiers = item.modifiers?.map { modifier -> etiquetaEnCocina(modifier.name, modifier.notes) } ?: emptyList(),
                    notes = item.notes,
                )
            }
            ?: emptyList()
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

    // MARK: - Imprimir ticket (hz:06263b22:D1)

    /**
     * «Reimprimir comanda» sólo se ofrece si el negocio tiene cocina: la MISMA regla con la que el cobro ya no avisa «No salió
     * la comanda» ([sinImpresoraDeCocina], D2 del 28-oct). En una cafetería sin cocina (sólo «Sin comanda» o sin estaciones, y
     * sin impresora de cocina en esta caja) el botón sólo podía decir en rojo «No salió la comanda de: SIN ESTACIÓN».
     * Como en D661 (rulings 49 y 80), a un «no hay cocina» sólo se le cree con la config DESCARGADA del servidor en este proceso:
     * una caja recién instalada, un arranque sin red o una copia vieja del aparato siguen ofreciendo el botón (Codex código r1 #1).
     * Es un flujo para que el detalle abierto cambie en cuanto llega la config o cambian las impresoras (#2), y sólo escucha
     * mientras una pantalla lo mira (Codex código r2 #3: «Usar puntos» guarda un ViewModel por cuenta). Límite declarado (r2 #1,
     * r3 #1 y #3): si el dueño agrega su PRIMERA cocina en el panel, el botón aparece en cuanto esta caja vuelve a traer la config
     * (la siguiente venta con productos, que la pide antes de rutear, o al abrir la app). Pedirla al abrir un pedido abría una
     * carrera de respuestas que podía dejar en disco una config vieja para la impresión sin red. Sin las dependencias (pruebas
     * viejas), como antes.
     */
    val ofreceComanda: StateFlow<Boolean> = run {
        val config = printConfigRepository
        val impresoras = printerService
        if (config == null || impresoras == null) {
            MutableStateFlow(true)
        } else {
            fun decide(c: com.avoqado.pos.printing.routing.PrintConfig, guardadas: List<com.avoqado.pos.printing.data.model.SavedPrinter>, descargada: String?) =
                venueId == null || descargada != venueId || !sinImpresoraDeCocina(guardadas, c)
            combine(config.config, impresoras.savedPrinters, config.descargada, ::decide)
                .stateIn(
                    viewModelScope,
                    SharingStarted.WhileSubscribed(5_000),
                    decide(config.config.value, impresoras.savedPrinters.value, config.descargada.value),
                )
        }
    }

    private val _imprimiendoTicket = MutableStateFlow(false)
    val imprimiendoTicket: StateFlow<Boolean> = _imprimiendoTicket.asStateFlow()

    /** Como [mensajeDeReimpresion]: el aviso es del pedido que lo pidió y reaparece si se vuelve a él. */
    private data class AvisoDelTicket(val orderId: String, val resultado: ResultadoDeReimpresion)

    private val _avisoDelTicket = MutableStateFlow<AvisoDelTicket?>(null)
    val avisoDelTicket: StateFlow<ResultadoDeReimpresion?> =
        combine(_avisoDelTicket, _selectedOrderId) { aviso, seleccionado ->
            aviso?.takeIf { it.orderId == seleccionado }?.resultado
        }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * Los cobros que tienen ticket, cada uno con su botón: los mismos que lista Ventas (todo menos PENDING y FAILED; Codex plan
     * r1 #1: también una cortesía en $0, sólo propina o un cobro viejo marcado REFUNDED), menos PROCESSING (una tarjeta sin
     * respuesta todavía) y menos las devoluciones, que el detalle manda en negativo (o en $0 con propina negativa).
     * Vacío si la venta todavía debe (Codex plan r1 #2: un abono de una cuenta abierta se reimprime en Ventas) o si quien está
     * no puede ver los cobros: el ticket lo arma el SERVIDOR (`GET /transactions/:paymentId`, `payments:read`), y sin lista de
     * permisos en el aparato, por puesto (Codex plan r1 #7 y código r1 #5).
     */
    fun cobrosConTicket(order: OrderDetail): List<OrderPaymentInfo> {
        val roles = roleManager ?: return emptyList()
        if (transactionRepository == null || printerService == null) return emptyList()
        if (order.paymentStatus in setOf("PENDING", "PARTIAL")) return emptyList()
        if (!roles.hasVenuePermission("payments:read", fallbackRoles = PUESTOS_CON_PAYMENTS_READ)) return emptyList()
        return order.payments.orEmpty().filter {
            it.status !in setOf("PENDING", "FAILED", "PROCESSING") && (it.amount > 0.0 || (it.amount == 0.0 && it.tipAmount >= 0.0))
        }
    }

    /**
     * hz:d97109a2:D2 (regla del mercado: Toast, Lightspeed, Fudo y Soft Restaurant reimprimen la venta entera): ¿se ofrece el ticket de
     * toda la venta? Sólo pagada en dos o más partes (el anticipo en línea es una), sin devoluciones, y no de plataforma ni de venta de
     * tarjetas de regalo, que no arman el completo ([com.avoqado.pos.payment.presentation.reciboFinalDeLaCuenta]).
     */
    fun ofreceTicketDeLaVenta(order: OrderDetail): Boolean {
        if (cuentas == null || order.paymentStatus != "PAID" || order.refundState != "NONE" || order.esCuentaDeTarjetas ||
            order.source in com.avoqado.pos.payment.data.fuentesDePlataforma
        ) return false
        val cobros = cobrosConTicket(order).filter { it.amount > 0 || it.tipAmount > 0 }
        val enLinea = (order.pagadoEnLineaCents ?: 0).coerceAtLeast(0)
        if (cobros.isEmpty() || cobros.size + (if (enLinea > 0) 1 else 0) < 2) return false
        // Codex r6 #3: si los pagos no suman la venta (un cobro de más) el papel no se arma: no se ofrece un botón que dirá que no.
        val total = order.preBillBalance?.orderTotalCents ?: return false
        return kotlin.math.abs(cobros.sumOf { it.amount.aCentavos() + it.tipAmount.aCentavos() } + enLinea - total) <= 1
    }

    /** Un solo papel con los productos y todas las formas de pago; su liga y su QR son los del último cobro, como al terminar de cobrar. */
    fun imprimirTicketDeLaVenta(orderId: String) {
        val order = selectedOrder.value?.takeIf { it.id == orderId && ofreceTicketDeLaVenta(it) } ?: return
        val ultimo = cobrosConTicket(order).filter { it.amount > 0 }.maxByOrNull { it.createdAt } ?: return
        imprimirTicket(orderId, ultimo.id, deLaVenta = true)
    }

    /**
     * Imprime el ticket de UN cobro en la(s) impresora(s) de recibos de esta caja, con la MISMA reimpresión de Ventas
     * ([imprimirTicketDelCobro]). Una venta pagada en partes da un botón por parte, como Ventas (Codex código r2 #4 y #5:
     * imprimirlos de un jalón obligaba a recordar cuáles ya salieron). Sin red no imprime: el ticket exacto lo da el servidor,
     * y se dice en ámbar.
     */
    fun imprimirTicket(orderId: String, paymentId: String, deLaVenta: Boolean = false) {
        if (_imprimiendoTicket.value) return
        val transacciones = transactionRepository ?: return
        val impresoras = printerService ?: return
        val order = selectedOrder.value?.takeIf { it.id == orderId } ?: return
        val cobro = cobrosConTicket(order).firstOrNull { it.id == paymentId } ?: return
        _imprimiendoTicket.value = true
        viewModelScope.launch {
            try {
                val lectura = transacciones.leerDetalle(cobro.id, secureStorage.userId, secureStorage.venueId)
                val transaccion = lectura.transaccion?.takeIf { it.id == cobro.id }
                val venta = if (deLaVenta) secureStorage.venueId?.let { cuentas?.cuentaEnSegundoPlano(it, orderId) } else null
                // Codex código r3 #4: si el cobro ya es de otra venta (lo movieron), su papel diría otro folio: no se imprime.
                val deOtraVenta = transaccion?.orderNumber != null && order.orderNumber.isNotBlank() && transaccion.orderNumber != order.orderNumber
                _avisoDelTicket.value = AvisoDelTicket(
                    orderId,
                    when {
                        deOtraVenta -> ResultadoDeReimpresion(TICKET_DE_OTRA_VENTA, TonoDelAviso.ERROR)
                        deLaVenta && transaccion != null && venta == null ->
                            ResultadoDeReimpresion(TICKET_DE_LA_VENTA_SIN_RESPUESTA, TonoDelAviso.AVISO)
                        transaccion != null -> imprimirTicketDelCobro(
                            transaccion, transacciones, impresoras, secureStorage.venueName ?: "Avoqado",
                        ) { base ->
                            // Sin el nombre del cobro: el de cada forma de pago lo da la cuenta («Vales», no «Otro»).
                            if (venta == null) base
                            else com.avoqado.pos.payment.presentation.reciboFinalDeLaCuenta(
                                base.copy(paymentMethod = null), venta, cobro.id,
                            )
                        }
                        lectura.sinRespuesta -> ResultadoDeReimpresion(TICKET_SIN_RED, TonoDelAviso.AVISO)
                        else -> ResultadoDeReimpresion(TICKET_NO_DISPONIBLE, TonoDelAviso.ERROR)
                    },
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("OrdersViewModel", "❌ El ticket del pedido ${order.orderNumber} no se pudo imprimir: ${e.message}", e)
                _avisoDelTicket.value = AvisoDelTicket(
                    orderId,
                    ResultadoDeReimpresion("Error al imprimir: ${e.message ?: "desconocido"}", TonoDelAviso.ERROR),
                )
            } finally {
                _imprimiendoTicket.value = false
            }
        }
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
                cargarDetalle(id, reintento = true)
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
        viewModelScope.launch {
            _searchText
                // drop(1) ANTES del debounce: la emisión inicial cruda no es una
                // búsqueda del usuario (la lección del fix de Transacciones — con
                // el orden invertido, teclear en los primeros 400 ms perdía la
                // primera búsqueda).
                .drop(1)
                .debounce(400)
                .collect { invalidateAndRefresh(porLaPersona = true) }
        }
    }
}
