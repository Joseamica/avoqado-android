package com.avoqado.pos.payment.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.RECHAZO_RONDA_CUENTA_COBRADA
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.core.domain.textoDePlan
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.orders.data.model.puedeCobrarseDesdeLaLista
import com.avoqado.pos.pos.data.CodigoLeido
import com.avoqado.pos.pos.data.LectorHidBus
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.pos.data.model.avisoDeCambioDePrecio
import com.avoqado.pos.pos.data.model.catalogAtMasNueva
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.routing.KitchenDeliveryPolicy
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.PrintRoutingMapper
import com.avoqado.pos.printing.routing.RoutableItem
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.RondaConLlave
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.buildTableRoundRequests
import com.avoqado.pos.tables.data.categoriaDelCatalogo
import com.avoqado.pos.tables.data.renglonDeCocinaDeRonda
import com.avoqado.pos.tables.data.restanteCents
import com.avoqado.pos.tables.presentation.TableOrderViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import retrofit2.HttpException
import java.net.SocketTimeoutException
import java.util.UUID
import javax.inject.Inject

/*
 * hz:nube0000:na59c6c6 · «Agregar productos» a la cuenta que nació al llegar una cita (Más › Cuentas).
 *
 * La regla: lo agregado sólo entra si la cuenta sigue como la CAJERA la vio. Cada envío lleva la versión que tenía en pantalla y el SERVIDOR,
 * bajo el candado de la cuenta, lo acepta sólo si nadie la movió. La app NUNCA lo reenvía sola con una versión más nueva: de dos envíos sobre
 * la misma cuenta entra uno, y la CAJERA ve cómo quedó antes de decidir. La llave (`sync:<llave>:<n>`) sólo sirve para reconocer lo propio
 * al volver a leerla. Por eso no hay cola sin red ni nada que recordar si se cierra a medias.
 */

// MARK: - Textos

internal object TextosDeAgregar {
    const val BOTON = "Agregar productos"
    const val ENVIANDO = "Agregando…"
    const val LISTO = "¡Agregado a la cuenta!"
    const val SIN_NADA = "Agregar a la cuenta"
    const val SIN_RED = "Sin conexión: para agregar productos necesitas internet"
    const val SIN_PERMISO = "No tienes permiso para agregar productos. Pídeselo a tu gerente."
    const val EN_DUDA = "No sabemos si se agregó. Toca «Agregar» otra vez: no se duplica."
    const val YA_SE_COBRO = "Esta cuenta ya se cobró. No se agregó: cóbralo en una venta nueva."
    const val SE_CANCELO = "Esta cuenta se canceló. No se agregó: cóbralo en una venta nueva."
    const val NO_SE_PUDO = "No se pudo agregar. Inténtalo de nuevo."
    const val SE_COBRA_APARTE = "Lo que se vende por peso y los combos se cobran aparte, en Cobrar."

    fun agregar(cents: Int) = "Agregar ${formatMoneyFromCents(cents)} a la cuenta"
    fun cambio(cuenta: OrderDetail) =
        "Esta cuenta cambió" + restanteCents(cuenta)?.let { ": ahora dice ${formatMoneyFromCents(it)}" }.orEmpty() + ". Revísala antes de agregar."
    fun agotado(producto: Product) = "«${producto.name}» ${TableOrderViewModel.AVISO_DE_AGOTADO}"
}

// MARK: - Reglas

/** Por qué el botón está en gris, o null si se puede tocar. [faltaPlan]: el texto del plan que trae la función, si el negocio no la tiene. */
internal fun porQueNoSeAgrega(enLinea: Boolean, permiso: Boolean, faltaPlan: String?): String? = when {
    faltaPlan != null -> faltaPlan
    !permiso -> TextosDeAgregar.SIN_PERMISO
    !enLinea -> TextosDeAgregar.SIN_RED
    else -> null
}

/**
 * ¿Se ofrece «Cobrar»? Lo de siempre y, además, el resto de la cuenta de una cita con un abono (hz:nube0000:na0fbdc0): ahí no hay carrito de
 * una venta partida que siga en otra caja, que es por lo que las demás se quedan sin él. Lo dice la cuenta que ya se ve: si la relectura
 * del cobro falla, queda su «Reintentar» y no una cuenta sin botones. Sin red manda la copia.
 */
internal fun seCobraDesdeLaCuenta(order: com.avoqado.pos.orders.data.model.OrderDetail, porTerminar: Boolean, enLinea: Boolean): Boolean =
    puedeCobrarseDesdeLaLista(order.cobrosConSaldo, order, porTerminar) || (enLinea && order.aceptaProductos == true)

internal sealed interface DesenlaceDelEnvio {
    data object Agregado : DesenlaceDelEnvio
    /** Ya no es la cuenta que se vio: se enseña la de ahora y decide la CAJERA. */
    data object Cambio : DesenlaceDelEnvio
    data class No(val motivo: String) : DesenlaceDelEnvio
    data object EnDuda : DesenlaceDelEnvio
}

/**
 * Qué pasó con un envío que no contestó «sí». [motivo]: el «no» del SERVIDOR ([motivoDelNo]). [leida]: la cuenta vuelta a leer, o null.
 * [habiaDuda]: ya se mandó antes con esta llave y no se supo. Un «no» es de este intento y del primero, que puede seguir en camino, no dice
 * nada: la duda sólo termina con una prueba en la cuenta (trae la llave, cambió, se cobró o se canceló) o saliendo.
 */
internal fun desenlaceDelEnvio(vista: OrderDetail, llave: String, motivo: String?, leida: OrderDetail?, habiaDuda: Boolean = false): DesenlaceDelEnvio = when {
    // Primero su llave: entró aunque se perdiera la respuesta y otra caja ya la haya cobrado.
    leida?.items.orEmpty().any { it.externalId?.startsWith("sync:$llave:") == true } -> DesenlaceDelEnvio.Agregado
    leida?.paymentStatus == "PAID" -> DesenlaceDelEnvio.No(TextosDeAgregar.YA_SE_COBRO)
    leida?.status == "CANCELLED" || leida?.status == "DELETED" -> DesenlaceDelEnvio.No(TextosDeAgregar.SE_CANCELO)
    leida != null && leida.version != vista.version -> DesenlaceDelEnvio.Cambio
    habiaDuda -> DesenlaceDelEnvio.EnDuda
    else -> motivo?.let(DesenlaceDelEnvio::No) ?: DesenlaceDelEnvio.EnDuda
}

/** El «no» del SERVIDOR en llano, o null si no se sabe si entró (sin respuesta, 5xx) o si la cuenta cambió: eso se decide leyéndola. */
internal fun motivoDelNo(error: Throwable): String? {
    val http = error as? HttpException ?: return null
    if (http.code() !in 400..499 || http.code() in setOf(408, 425, 429)) return null
    val cuerpo = try { http.response()?.errorBody()?.string() } catch (_: Exception) { null }
    if (http.code() == 409 && cuerpo?.contains("VERSION_CONFLICT") == true) return null
    return when {
        // Estos dos los escribe el SERVIDOR en inglés; sólo se ven si además no se pudo volver a leer la cuenta.
        cuerpo?.contains(RECHAZO_RONDA_CUENTA_COBRADA) == true -> TextosDeAgregar.YA_SE_COBRO
        http.code() == 404 -> TextosDeAgregar.NO_SE_PUDO
        else -> ServerErrorText.fromResponseBody(cuerpo, TextosDeAgregar.NO_SE_PUDO)
    }
}

/**
 * Lo que sale en papel al agregar: lo de las estaciones sin pantalla. Lo de una estación con pantalla (y lo que no tiene estación, si el
 * negocio usa pantallas: el SERVIDOR lo pone en todas) aparece ahí al cobrar, como en cualquier venta sin mesa; en papel ahora, se haría dos veces.
 */
internal fun loQueSaleEnPapelAlAgregar(items: List<RoutableItem>, config: PrintConfig): List<RoutableItem> {
    val planes = PrintRoutingMapper.rutear(items, config, omitirSinComanda = true).plans
    val usaPantallas = config.stations.any { it.active && it.hasKitchenDisplay }
    val enPantalla = KitchenDeliveryPolicy.planesConPantalla(planes, config) + planes.filter { usaPantallas && it.stationId == null }
    val deOtraHora = enPantalla.flatMap { plan -> plan.lines.flatMap { it.orderItemIds } }.toSet()
    return items.filter { it.orderItemId !in deOtraHora }
}

/** Las pantallas que dijo el SERVIDOR sobre las que la caja recordaba; null = no lo dijo. */
private fun PrintConfig.conPantallas(ids: List<String>?): PrintConfig =
    if (ids == null) this else copy(stations = stations.map { it.copy(hasKitchenDisplay = it.id in ids) })

// MARK: - El selector

@HiltViewModel
class AgregarProductosViewModel @Inject constructor(
    private val repository: TableServiceRepository,
    private val catalogo: ProductsRepository,
    private val storage: SecureStorage,
    private val planes: PlanManager,
    private val impresion: PrintConfigRepository,
    private val comandas: ComandaDispatcher,
    private val libreta: ComandasPendientesStore,
    private val lector: LectorHidBus,
) : ViewModel() {
    /** [cuenta]: la que la CAJERA tiene a la vista; null = cerrado. [llave] cambia con lo elegido: si no cambia, es el mismo envío. */
    data class Estado(
        val cuenta: OrderDetail? = null,
        val lineas: List<CartItem> = emptyList(),
        val llave: String = "",
        val enviando: Boolean = false,
        /**
         * Con un envío que no se sabe si entró, las estaciones con que salió; null = sin duda. Mientras tanto lo elegido no se toca: otra
         * selección sería otro envío, y el de antes ya no se reconocería aunque hubiera entrado (se pediría cobrarlo dos veces).
         */
        val enDuda: PrintConfig? = null,
        val aviso: String? = null,
    ) {
        val congelado: Boolean get() = enviando || enDuda != null
        val totalCents: Int get() = lineas.sumOf { it.totalPrice }
        val puedeAgregar: Boolean get() = cuenta?.aceptaProductos == true && cuenta.version != null && lineas.isNotEmpty()
    }

    /** Lo último que entró, para decirlo en su cuenta. [cambioDePrecio]: lo que el SERVIDOR cobró distinto de lo que se vio. */
    data class Agregado(val orderId: String, val cambioDePrecio: String?)

    private val _estado = MutableStateFlow(Estado())
    val estado: StateFlow<Estado> = _estado.asStateFlow()
    private val _agregado = MutableStateFlow<Agregado?>(null)
    val agregado: StateFlow<Agregado?> = _agregado.asStateFlow()
    private var sesion = storage.generacion

    val productos: StateFlow<List<Product>> get() = catalogo.products
    val categorias: StateFlow<List<ProductCategory>> get() = catalogo.categories
    val cargando: StateFlow<Boolean> get() = catalogo.isLoading
    val codigosEscaneados: SharedFlow<CodigoLeido> get() = lector.leidos
    fun procesarTecla(evento: android.view.KeyEvent): Boolean = lector.procesar(evento)

    init {
        // Otra persona u otra sucursal: lo elegido era de quien se fue. Un envío en camino termina solo (y saca su comanda).
        viewModelScope.launch {
            storage.generacionDeSesion.drop(1).collect {
                _estado.value = Estado()
                _agregado.value = null
            }
        }
    }

    fun porQueNo(enLinea: Boolean): String? = porQueNoSeAgrega(
        enLinea = enLinea,
        permiso = RoleManager(storage).canAddToOrders,
        faltaPlan = if (planes.hasFeature(FUNCION)) null else textoDePlan(planes.requiredTierLabel(FUNCION).orEmpty()) { "Incluido en el Plan $it" },
    )

    fun abrir(cuenta: OrderDetail) {
        sesion = storage.generacion
        _agregado.value = null
        _estado.value = Estado(cuenta = cuenta)
        viewModelScope.launch { catalogo.fetchProducts(enSegundoPlano = true) }
        storage.venueId?.let { viewModelScope.launch { impresion.refreshConTope(it) } }
    }

    /** Mientras viaja no se cierra: en unos segundos (20 como mucho) ya se sabe. */
    fun cerrar() = _estado.update { if (it.enviando) it else Estado() }

    fun descartarAgregado() { _agregado.value = null }

    /** Un toque en la cuadrícula. Agotado avisa y no bloquea, como en Mesas. */
    fun tocar(producto: Product) = cambiar(TextosDeAgregar.agotado(producto).takeIf { producto.isOutOfStock }) { lineas ->
        val igual = lineas.firstOrNull {
            (it.type as? CartItemType.ProductItem)?.productId == producto.id && it.unitPrice == producto.priceInCents &&
                it.selectedModifiers.isEmpty() && it.itemNote.isNullOrBlank()
        }
        if (igual == null) lineas + renglon(producto)
        else lineas.map { if (it === igual) it.copy(quantity = it.quantity + 1, catalogAt = catalogAtMasNueva(it.catalogAt, producto.catalogAt)) else it }
    }

    fun agregarConOpciones(producto: Product, cantidad: Int, opciones: List<SelectedModifier>, nota: String?) =
        cambiar(TextosDeAgregar.agotado(producto).takeIf { producto.isOutOfStock }) { it + renglon(producto, cantidad, opciones, nota) }

    fun cambiarCantidad(id: String, cantidad: Int) = cambiar { lineas ->
        lineas.mapNotNull { if (it.id != id) it else it.copy(quantity = cantidad).takeIf { cantidad >= 1 } }
    }

    fun ponerNota(id: String, nota: String?) = cambiar { lineas -> lineas.map { if (it.id == id) it.copy(itemNote = nota?.ifBlank { null }) else it } }

    private fun renglon(producto: Product, cantidad: Int = 1, opciones: List<SelectedModifier> = emptyList(), nota: String? = null) = CartItem(
        type = CartItemType.ProductItem(producto.id), name = producto.name, unitPrice = producto.priceInCents, quantity = cantidad,
        categoryId = categoriaDelCatalogo(producto), selectedModifiers = opciones, itemNote = nota, catalogAt = producto.catalogAt,
    )

    /** Otra selección es otro envío: llave nueva, y el aviso era de la de antes. Con uno en camino o en duda no se toca nada. */
    private fun cambiar(aviso: String? = null, como: (List<CartItem>) -> List<CartItem>) = _estado.update {
        if (it.cuenta == null || it.congelado) it else it.copy(lineas = como(it.lineas), llave = UUID.randomUUID().toString(), aviso = aviso)
    }

    // MARK: - El envío

    fun agregar() {
        val antes = _estado.value
        val vista = antes.cuenta ?: return
        if (antes.enviando || !antes.puedeAgregar) return
        val venue = storage.venueId
        if (venue == null || storage.generacion != sesion) { _estado.value = Estado(); return }
        _estado.value = antes.copy(enviando = true, aviso = null)
        // Se termina aunque la pantalla se cierre: si entró, su comanda tiene que salir.
        viewModelScope.launch { withContext(NonCancellable) { enviar(venue, vista, antes.lineas, antes.llave, antes.enDuda) } }
    }

    private suspend fun enviar(venue: String, vista: OrderDetail, lineas: List<CartItem>, llave: String, deCuandoSalio: PrintConfig?) {
        // Papel o pantalla lo dice el SERVIDOR al contestar. Si su respuesta se pierde, lo que la caja sabía ANTES de mandar: una pantalla que el
        // dueño prenda con esto en camino sólo enseña lo que llegue desde entonces, y no saldría en ninguna de las dos.
        val config = deCuandoSalio ?: try { impresion.savedConfig(venue) } catch (_: Exception) { impresion.getCurrentConfig() }
        val pedido = RondaConLlave.conLlaves(buildTableRoundRequests(lineas), llave)
        val respuesta = withTimeoutOrNull(TOPE_DEL_ENVIO_MS) { repository.addRound(venue, vista.id, pedido, vista.version ?: 0) }
            ?: Result.failure(SocketTimeoutException("Sin respuesta en $TOPE_DEL_ENVIO_MS ms"))
        val leida = if (respuesta.isSuccess) null else withTimeoutOrNull(TOPE_DE_LA_RELECTURA_MS) { repository.cuentaEnSegundoPlano(venue, vista.id) }
        val desenlace = respuesta.exceptionOrNull()?.let { desenlaceDelEnvio(vista, llave, motivoDelNo(it), leida, habiaDuda = deCuandoSalio != null) } ?: DesenlaceDelEnvio.Agregado
        // Si entró otra persona, el selector ya se cerró y a ella no se le dice nada.
        val sigueAqui = _estado.value.let { it.enviando && it.llave == llave }
        if (sigueAqui) {
            _estado.value = if (desenlace == DesenlaceDelEnvio.Agregado) Estado() else _estado.value.copy(
                enviando = false,
                enDuda = config.takeIf { desenlace == DesenlaceDelEnvio.EnDuda },
                // Lo que se vuelve a leer es lo que la CAJERA tiene a la vista: su siguiente toque ya va con esa versión.
                cuenta = leida ?: vista,
                aviso = when (desenlace) {
                    is DesenlaceDelEnvio.No -> desenlace.motivo
                    DesenlaceDelEnvio.Cambio -> TextosDeAgregar.cambio(leida ?: vista)
                    else -> TextosDeAgregar.EN_DUDA
                },
            )
        }
        if (desenlace != DesenlaceDelEnvio.Agregado) return
        if (sigueAqui) _agregado.value =
            Agregado(vista.id, respuesta.getOrNull()?.priceChanges?.takeIf { it.isNotEmpty() }?.let { avisoDeCambioDePrecio(it) })
        imprimir(venue, vista, lineas, config.conPantallas(respuesta.getOrNull()?.estacionesConPantalla))
    }

    /** Sólo cuando ya consta que entró. Lo lleva el despachador, con sus reintentos y su hoja en disco: el aviso «No salió la comanda» es el de siempre. */
    private fun imprimir(venue: String, cuenta: OrderDetail, lineas: List<CartItem>, config: PrintConfig) {
        val enPapel = loQueSaleEnPapelAlAgregar(lineas.map { renglonDeCocinaDeRonda(TableOrderViewModel.PendingLine(it, course = null)) }, config)
        if (enPapel.isEmpty()) return
        comandas.despacharEnFondo(
            venueId = venue,
            orderNumber = cuenta.orderNumber.ifBlank { cuenta.id.takeLast(4) },
            pedidos = listOf(ComandaDispatcher.Pedido(
                lines = enPapel, orderType = "Reservación", configCongelada = config, omitirSinComanda = true, hoja = libreta.hoja(),
                sinEstaciones = com.avoqado.pos.core.domain.printing.NoStationsFallback.CadaImpresoraDeCocina,
            )),
            orderId = cuenta.id,
            alCambiarEstado = { estado ->
                // Lo que se puede reimprimir ya está en la libreta, que lo reintenta y lo avisa. Sin cocina no hay comanda que avisar.
                if (estado is EstadoDeComanda.NoSalio && !estado.sinImpresoraDeCocina && estado.trabajo == null) libreta.avisarSinTrabajo(estado, venue)
            },
        )
    }

    private companion object {
        /** La que pide el SERVIDOR para agregar a una cuenta abierta. */
        const val FUNCION = "TABLE_SERVICE"
        const val TOPE_DEL_ENVIO_MS = 15_000L
        const val TOPE_DE_LA_RELECTURA_MS = 5_000L
    }
}
