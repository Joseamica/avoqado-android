package com.avoqado.pos.onlineorders.presentation

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.onlineorders.data.AccionDeFolio
import com.avoqado.pos.onlineorders.data.FoliosCobradosConTarjeta
import com.avoqado.pos.onlineorders.data.LlavesDeAutorizacion
import com.avoqado.pos.onlineorders.data.ImpresionDePedidoEnLinea
import com.avoqado.pos.onlineorders.data.OnlineOrdersRepository
import com.avoqado.pos.onlineorders.data.ResultadoImpresion
import com.avoqado.pos.onlineorders.data.VentanaALaVista
import com.avoqado.pos.onlineorders.data.VigilanteDePedidosEnLinea
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.EfectivoDelPedido
import com.avoqado.pos.onlineorders.domain.AccionResultado
import com.avoqado.pos.onlineorders.domain.GuardadoParaCaja
import com.avoqado.pos.onlineorders.domain.HuellaDeFolio
import com.avoqado.pos.onlineorders.domain.ListaPorCobrar
import com.avoqado.pos.onlineorders.domain.ListaPorPagar
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.OnlineOrderItem
import com.avoqado.pos.onlineorders.domain.OnlineOrderStatus
import com.avoqado.pos.onlineorders.domain.PedidoPorCobrar
import com.avoqado.pos.onlineorders.domain.PrecioDeRenglon
import com.avoqado.pos.onlineorders.domain.ResultadoCancelarGuardado
import com.avoqado.pos.onlineorders.domain.ResultadoYaLlego
import com.avoqado.pos.onlineorders.domain.ResultadoYaLlegoPagado
import com.avoqado.pos.onlineorders.domain.dijoQueNo
import com.avoqado.pos.payment.data.model.PaymentItem
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.IOException
import java.math.BigDecimal
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val TAG = "🛎 PedidosEnLinea-Bandeja"

/** Las cuatro secciones de la bandeja. «Hoy» es todo lo que ya no está abierto (cerrado, rechazado, vencido, cancelado). */
data class SeccionesBandeja(
    val porAceptar: List<OnlineOrder> = emptyList(),
    val enPreparacion: List<OnlineOrder> = emptyList(),
    val listos: List<OnlineOrder> = emptyList(),
    val hoy: List<OnlineOrder> = emptyList(),
) {
    val vacia: Boolean get() = porAceptar.isEmpty() && enPreparacion.isEmpty() && listos.isEmpty() && hoy.isEmpty()
}

/** Cómo se ve la entrada «Pedidos en línea» del menú «Más». */
enum class EntradaPedidosEnLinea { OCULTA, TEASER, ABIERTA }

/**
 * R14: la entrada depende de `orders:read`, NO del plan: el servidor deja atender los pedidos que ya existen aunque el plan venza.
 * Sin plan **y** sin pedidos abiertos se queda a la vista con su candado (teaser, como Reservaciones). PURA.
 */
fun entradaDePedidosEnLinea(
    puedeLeer: Boolean,
    tienePlan: Boolean,
    hayPedidosAbiertos: Boolean,
    // Rappi 2b (founder «D2-a»): la entrada también se abre con un canal de reparto o con pedidos de reparto por cobrar.
    tieneReparto: Boolean = false,
    // «Se prepara al llegar»: con la sección a la vista ([seccionAlLlegarVisible]) la entrada se abre aunque no haya plan.
    hayAlLlegar: Boolean = false,
): EntradaPedidosEnLinea = when {
    !puedeLeer -> EntradaPedidosEnLinea.OCULTA
    tienePlan || hayPedidosAbiertos || tieneReparto || hayAlLlegar -> EntradaPedidosEnLinea.ABIERTA
    else -> EntradaPedidosEnLinea.TEASER
}

/** «Ver» del banner: la solicitud abre la pantalla salvo que la persona no pueda ni leer pedidos. PURA. */
fun debeAbrirBandeja(solicitada: Boolean, entrada: EntradaPedidosEnLinea): Boolean =
    solicitada && entrada != EntradaPedidosEnLinea.OCULTA

/**
 * D661 · R2-6: un pagado en línea al que el SERVIDOR contestó «confirmando el pago» ([marcas]) se pinta «Cobrándose en otra caja…» aunque la
 * lista de la pantalla sea la de antes del 409 (la relectura falló). PURA.
 */
fun conCobrandoEnOtraCaja(tarjeta: com.avoqado.pos.onlineorders.domain.TarjetaPorAbrir, marcas: Set<String>) =
    if (tarjeta.orderId in marcas && !tarjeta.cobrando) tarjeta.copy(cobrando = true) else tarjeta

/** Dinero para pintar: `$185.50`, siempre con el formato del negocio (no el del idioma del aparato). */
fun formatoPesos(centavos: Long): String = formatMoney(BigDecimal.valueOf(centavos, 2).toDouble())

private val FORMATO_HORA = DateTimeFormatter.ofPattern("HH:mm")

/** Cuándo se pidió, con su día si no fue hoy (hz:be9ff982:D1). [ahora]: la hora del SERVIDOR. */
fun horaDelPedido(pedido: OnlineOrder, ahora: java.time.Instant): String = horaConDia(pedido.createdAt, ahora)

/** La hora en la zona del NEGOCIO, no la del reloj del aparato. */
fun horaDelNegocio(instante: java.time.Instant): String = VenueTimeZone.at(instante).format(FORMATO_HORA)

/** Rappi 2b: «Venta $175 · Propina $20 · Rappi $10»; la propina y la parte de la plataforma salen sólo si no son 0. PURA. */
fun desgloseDe(pedido: PedidoPorCobrar): String = TextosPedidosEnLinea.desgloseDeReparto(
    venta = formatoPesos(pedido.saleCents),
    propina = pedido.tipCents.takeIf { it > 0 }?.let(::formatoPesos),
    plataforma = pedido.thirdPartyLabel,
    terceros = pedido.thirdPartyCents.takeIf { it > 0 }?.let(::formatoPesos),
)

/**
 * Task A3: la pantalla «Pedidos en línea».
 *
 * - Mientras está a la vista ([mientrasSeVe]) lee `status=all` cada 10 s **con** la cabecera de latido (R13) si la ventana se ve
 *   ([VentanaALaVista]); minimizada en WINDOWS ⇒ sin cabecera. Cerrada la pantalla, no consulta nada.
 * - Aceptar, rechazar, «Listo», «Entregado», cancelar y pausar son sólo en línea y NO se encolan. Tras CADA acción relee la
 *   bandeja: nunca actualiza a ciegas. El 409 con el estado que se quería ya llega como `Hecho` (A1): sin error.
 * - Sin red es un estado normal: texto neutro, la última lista se conserva.
 * - Los permisos (nombres EXACTOS del servidor) esconden los botones; la acción además se niega aquí por si algo la llama. La
 *   pausa NO se niega: sin `online-orders:pause` el servidor responde 403 `overridable` y el interceptor pide el PIN del gerente.
 */
@HiltViewModel
class OnlineOrdersViewModel internal constructor(
    private val repositorio: OnlineOrdersRepository,
    private val permisoActualizar: () -> Boolean,
    private val permisoCancelar: () -> Boolean,
    private val tienePlan: () -> Boolean,
    private val hayPedidosAbiertos: () -> Boolean,
    private val ventanaALaVista: StateFlow<Boolean> = VentanaALaVista.aLaVista,
    private val sondearVigilante: () -> Unit = {},
    private val imprimirSiToca: suspend (OnlineOrder) -> ResultadoImpresion = { ResultadoImpresion.OtroAparato },
    private val reimprimirPedido: suspend (OnlineOrder) -> ResultadoImpresion = { ResultadoImpresion.NoSalio },
    private val efectivoDelPedido: suspend (orderId: String) -> EfectivoDelPedido = { EfectivoDelPedido.NINGUNO },
    private val efectivoYaSubido: suspend (orderId: String) -> Boolean = { false },
    /** D13: los cobros en efectivo de la orden que tiene este aparato, en cualquier estado (`CashPaymentRepository.cobrosDelPedido`). */
    private val cobrosEnEfectivo: suspend (orderId: String) -> List<com.avoqado.pos.payment.domain.DineroDeLaOrden> = { emptyList() },
    private val permisoCobrar: () -> Boolean = { true },
    // Rappi 2b: «Rappi · por cobrar». Por omisión, sin reparto (las pruebas de la tienda web no cambian).
    private val leerPorCobrar: suspend (cursor: String?) -> Result<ListaPorCobrar> = { Result.success(LISTA_NO_DISPONIBLE) },
    private val porCobrarGuardado: suspend () -> ListaPorCobrar? = { null },
    private val tieneCanalDeReparto: () -> Boolean = { false },
    // Tienda híbrida (A2): «Por pagar» y «Por entregar». Por omisión, sin folios (las pruebas de la bandeja no cambian).
    private val leerPorPagar: suspend (conLatido: Boolean, seccion: String?, cursor: String?) -> Result<ListaPorPagar> =
        { _, _, _ -> Result.success(LISTA_FOLIOS_NO_DISPONIBLE) },
    private val foliosGuardados: suspend () -> ListaPorPagar? = { null },
    private val ahoraMs: () -> Long = System::currentTimeMillis,
    /** A3: los pedidos con efectivo de este aparato en la cola -> lo cobrado (`CashPaymentRepository.efectivoEnColaPorPedido`). */
    private val efectivoEnCola: suspend () -> Map<String, Long> = { emptyMap() },
    /** R100 (c): las marcas «aquí ya se cobró con tarjeta» de la bandeja (las escribe `TerminalPaymentService`). */
    private val foliosConTarjeta: FoliosCobradosConTarjeta = FoliosCobradosConTarjeta.enMemoria(),
    /** R100 (b) y (d): los cobros con tarjeta de este aparato que siguen en la lista durable, del negocio dado. */
    private val cobrosConTarjeta: (venueId: String?) -> List<com.avoqado.pos.payment.data.ContextoDeCobro> = { emptyList() },
    /** El negocio de ahora: una marca sólo la suelta una lectura del MISMO negocio. */
    private val venueActual: () -> String? = { null },
    /** R101: lo escondido se guarda en la MISMA copia que la lista de folios (`OnlineOrdersRepository.guardarOcultos`). */
    private val guardarOcultos: suspend (Map<String, HuellaDeFolio>) -> Unit = {},
    /** A1 (e): un cobro con saldo de esta orden mandado y sin confirmar (`SolicitudesDeTarjeta.cuentaTrabada`). */
    private val saldoEnDuda: (orderId: String) -> Boolean = { false },
    /** D661: tras abrir un pagado en línea, el vigilante relee «Por pagar» ya (el sonido para sin esperar su compás). */
    private val sondearFoliosDelVigilante: () -> Unit = {},
    /** «Se prepara al llegar»: la búsqueda del SERVIDOR (`q`) y sus páginas. */
    private val leerAlLlegar: suspend (q: String, cursor: String?) -> Result<ListaPorPagar> =
        { q, cursor -> repositorio.porPagar(false, SECCION_AL_LLEGAR, cursor, q = q) },
    /** Permisos 4e-1 (hz:1c2e2347:D7): el switch «PIN de gerente» del negocio. Apagado, todo se ve como hoy. */
    private val pinPrendido: () -> Boolean = { false },
    /** El teclado del gerente: el token atado a [llave], o null si lo cerró o no sirvió (`preauthorize` + `tomarPreautorizado`). */
    private val pedirPin: suspend (permiso: String, llave: String, contexto: String) -> String? = { _, _, _ -> null },
    /** Quién usa la caja (`SecureStorage.userId`): un PIN sólo le sirve a quien lo pidió. */
    private val persona: () -> String? = { null },
    /** El sello de sesión (`SecureStorage.generacion`): sube cada vez que entra o sale alguien. */
    private val generacion: () -> Long = { 0L },
    /** «Aceptar» con PIN: la comanda de ese pedido se reclama con el mismo token (`ImpresionDePedidoEnLinea`). */
    private val recordarAutorizacionDeComanda: (orderId: String, persona: String, token: String) -> Unit = { _, _, _ -> },
    /** hz:a5bfc2b4:D1: «Preparar ya» se tocó en ESTA caja: si su comanda no sale, aquí se avisa (`ImpresionDePedidoEnLinea.adelantadoAqui`). */
    private val adelantadoAqui: (OnlineOrder) -> Unit = {},
    /** hz:be9ff982:D1: lo mismo con «Ya llegó» de uno ya pagado, del que sólo se tiene su renglón (`ImpresionDePedidoEnLinea.llegoAqui`). */
    private val llegoAqui: (GuardadoParaCaja) -> Unit = {},
    /** hz:be9ff982:D1: el SERVIDOR contestó que sí llegó: su comanda debe salir ya (`ImpresionDePedidoEnLinea.quedoRegistrada`). */
    private val quedoRegistrada: (orderId: String) -> Unit = {},
    /** hz:a5bfc2b4:D1: el SERVIDOR contestó que no: ya no se cuenta como adelantado aquí (`ImpresionDePedidoEnLinea.noSeAdelanto`). */
    private val noSeAdelanto: (orderId: String) -> Unit = {},
    /** hz:24d26862:D5: el teclado del PIN tapa la bandeja desde la raíz de la app; al cerrarse, sus botones esperan como con las demás ventanas. */
    val tecladoDelGerente: StateFlow<Any?> = MutableStateFlow(null),
) : ViewModel() {

    @Inject
    constructor(
        repositorio: OnlineOrdersRepository,
        roleManager: RoleManager,
        planManager: PlanManager,
        vigilante: VigilanteDePedidosEnLinea,
        impresion: ImpresionDePedidoEnLinea,
        syncOutbox: Provider<SyncOutbox>,
        cashPaymentRepository: CashPaymentRepository,
        foliosCobradosConTarjeta: FoliosCobradosConTarjeta,
        terminalPaymentService: com.avoqado.pos.payment.data.TerminalPaymentService,
        secureStorage: com.avoqado.pos.core.data.local.SecureStorage,
        coordinador: com.avoqado.pos.core.data.network.ManagerOverrideCoordinator,
        tpvSettingsRepository: com.avoqado.pos.tpvsettings.data.TpvSettingsRepository,
    ) : this(
        repositorio = repositorio,
        permisoActualizar = { roleManager.canOperateOnlineOrders },
        permisoCobrar = { roleManager.hasVenuePermission("payments:create", setOf("WAITER", "CASHIER", "MANAGER", "ADMIN", "OWNER", "SUPERADMIN")) },
        permisoCancelar = { roleManager.canCancelOnlineOrders },
        tienePlan = { planManager.hasFeature("ONLINE_ORDERING") },
        hayPedidosAbiertos = { vigilante.hayPedidosAbiertos.value },
        sondearVigilante = vigilante::sondearYa,
        sondearFoliosDelVigilante = vigilante::sondearFoliosYa,
        // El deviceId del outbox, NO uno nuevo (regla de offline-first): sin él no se reclama nada.
        imprimirSiToca = { pedido ->
            val deviceId = try { syncOutbox.get().deviceId } catch (e: Exception) { null }
            if (deviceId == null) ResultadoImpresion.NoSalio else impresion.imprimirSiToca(pedido, deviceId)
        },
        reimprimirPedido = { pedido -> impresion.reimprimir(pedido) },
        efectivoDelPedido = cashPaymentRepository::efectivoDelPedido,
        efectivoYaSubido = cashPaymentRepository::huboEfectivoSubido,
        cobrosEnEfectivo = { cashPaymentRepository.cobrosDelPedido(it) },
        leerPorCobrar = { cursor -> repositorio.porCobrar(cursor) },
        porCobrarGuardado = { repositorio.porCobrarGuardado() },
        tieneCanalDeReparto = { planManager.hasFeature("DELIVERY_CHANNELS") },
        leerPorPagar = { conLatido, seccion, cursor -> repositorio.porPagar(conLatido, seccion, cursor) },
        foliosGuardados = { repositorio.porPagarGuardado() },
        efectivoEnCola = cashPaymentRepository::efectivoEnColaPorPedido,
        foliosConTarjeta = foliosCobradosConTarjeta,
        cobrosConTarjeta = terminalPaymentService::cobrosConTarjetaDelNegocio,
        venueActual = { secureStorage.venueId },
        guardarOcultos = { repositorio.guardarOcultos(it) },
        saldoEnDuda = { orderId ->
            secureStorage.venueId?.let {
                com.avoqado.pos.giftcards.domain.SolicitudesDeTarjeta.cuentaTrabada(secureStorage.giftCardRequestsJson, it, orderId)
            } == true
        },
        pinPrendido = { tpvSettingsRepository.managerPinOverrideEnabled.value },
        // Permisos 4e-1 (hz:1c2e2347:D7): el coordinador guarda UN token por permiso y llave (45 s, un uso); se toma en seguida y se
        // copia al caché propio de la pantalla ([pines]), que lo reusa si se pierde la respuesta.
        pedirPin = { permiso, llave, contexto ->
            if (coordinador.preauthorize(permiso, llave, contexto)) coordinador.tomarPreautorizado(permiso, llave) else null
        },
        persona = { secureStorage.userId },
        generacion = { secureStorage.generacion },
        recordarAutorizacionDeComanda = impresion::recordarAutorizacionDeComanda,
        adelantadoAqui = impresion::adelantadoAqui,
        llegoAqui = impresion::llegoAqui,
        quedoRegistrada = impresion::quedoRegistrada,
        noSeAdelanto = impresion::noSeAdelanto,
        tecladoDelGerente = coordinador.prompt,
    )

    private val _secciones = MutableStateFlow(SeccionesBandeja())
    val secciones: StateFlow<SeccionesBandeja> = _secciones.asStateFlow()

    private val _sinConexion = MutableStateFlow(false)

    /** La última lectura falló por falta de red: banner neutro «Sin conexión: no llegan pedidos nuevos». */
    val sinConexion: StateFlow<Boolean> = _sinConexion.asStateFlow()

    private val _pausadaSola = MutableStateFlow(false)

    /** D662 parte 2: la tienda se pausó sola (2 pedidos seguidos sin aceptar), según la última lectura buena de la Bandeja. */
    val pausadaSola: StateFlow<Boolean> = _pausadaSola.asStateFlow()

    private val _aviso = MutableStateFlow<String?>(null)

    /** Texto neutro de lo último que pasó con una acción (ya no disponible, reintenta, error del servidor). */
    val aviso: StateFlow<String?> = _aviso.asStateFlow()

    private val _ocupados = MutableStateFlow<Set<String>>(emptySet())

    /** Pedidos con una acción en vuelo: sus botones se apagan y un segundo toque no hace nada. */
    val ocupados: StateFlow<Set<String>> = _ocupados.asStateFlow()

    private val _cobrandoEnOtraCaja = MutableStateFlow<Set<String>>(emptySet())

    /**
     * D661 · R2-6: pagados en línea a los que el SERVIDOR dijo «confirmando el pago» (otra caja los cobra) y que ninguna lectura buena
     * POSTERIOR ha vuelto a ver. Su botón dice «Cobrándose en otra caja…» ([conCobrandoEnOtraCaja]) y «Abrir y cobrar» no los abre.
     */
    val cobrandoEnOtraCaja: StateFlow<Set<String>> = _cobrandoEnOtraCaja.asStateFlow()

    /** R2-6: orderId -> la última lectura de «Por pagar» que ya había salido cuando llegó el 409 (sólo una posterior suelta la marca). */
    private val confirmandoFolio = mutableMapOf<String, Long>()

    private val _hayMas = MutableStateFlow(false)

    /** Quedan activos (en preparación / listos) sin traer: «Cargar más». */
    val hayMas: StateFlow<Boolean> = _hayMas.asStateFlow()

    private val _cargandoMas = MutableStateFlow(false)
    val cargandoMas: StateFlow<Boolean> = _cargandoMas.asStateFlow()

    private val _hoyRecortado = MutableStateFlow(false)

    /** El servidor recortó la lista: en «Hoy» va la línea «Se muestran los últimos 50». */
    val hoyRecortado: StateFlow<Boolean> = _hoyRecortado.asStateFlow()

    private val _cargando = MutableStateFlow(true)

    /** Todavía no llegó la primera lectura de esta apertura. */
    val cargando: StateFlow<Boolean> = _cargando.asStateFlow()

    private val _leyoAlgunaVez = MutableStateFlow(false)

    /** Hubo al menos una lectura buena: sólo entonces «No hay pedidos por ahora» dice la verdad. */
    val leyoAlgunaVez: StateFlow<Boolean> = _leyoAlgunaVez.asStateFlow()

    private val _noSePudoLeer = MutableStateFlow(false)

    /** La última lectura falló por algo que NO es falta de red (403, 5xx, JSON roto): aviso neutro. */
    val noSePudoLeer: StateFlow<Boolean> = _noSePudoLeer.asStateFlow()

    private val _desfaseDelServidorMs = MutableStateFlow(0L)

    /** hz:a5bfc2b4:D1: lo que se le suma al reloj de este aparato para dar la hora del SERVIDOR, según la última bandeja leída. */
    val desfaseDelServidorMs: StateFlow<Long> = _desfaseDelServidorMs.asStateFlow()

    /** La hora del SERVIDOR: con ella se decide «hoy» y «mañana» de una salida. Sin ninguna lectura todavía, la del aparato. */
    fun horaDelServidor(): java.time.Instant = java.time.Instant.ofEpochMilli(ahoraMs() + _desfaseDelServidorMs.value)

    val puedeActualizar: Boolean get() = permisoActualizar()
    val puedeCobrar: Boolean get() = permisoCobrar()
    val puedeCancelar: Boolean get() = permisoCancelar()

    /**
     * Permisos 4e-1 (hz:1c2e2347:D7): con el «PIN de gerente» prendido, la cajera VE «Aceptar», «Rechazar», «Listo» y «Entregado» (y
     * «Cancelar») aunque su puesto no los tenga: al tocar, un gerente pone su PIN atado a ESE pedido y ESA acción. Apagado, como hoy. Los
     * `puede…` no cambian: siguen mandando en «Reimprimir», «Cobrar» y «Abrir y cobrar».
     */
    val muestraAccionesDePedido: Boolean get() = permisoActualizar() || pinPrendido()
    val muestraCancelar: Boolean get() = permisoCancelar() || pinPrendido()

    private val _porCobrar = MutableStateFlow<ListaPorCobrar?>(null)

    /** Rappi 2b: «Rappi · por cobrar». null = todavía no se sabe (ni del aparato ni del servidor). */
    val porCobrar: StateFlow<ListaPorCobrar?> = _porCobrar.asStateFlow()

    /** Tienda web (plan o pedidos web abiertos): las cuatro secciones y la pausa. */
    val muestraTienda: Boolean get() = tienePlan() || hayPedidosAbiertos() || seccionAlLlegarVisible(_porPagar.value)

    /** Canal de reparto (plan) o pedidos de reparto por cobrar ya vistos: la sección «Rappi · por cobrar» (R14). */
    val muestraReparto: Boolean get() = tieneCanalDeReparto() || _porCobrar.value?.pedidos?.isNotEmpty() == true

    /** Sin tienda y sin reparto la pantalla es sólo el teaser. Cambia sola si el descubrimiento encuentra pedidos por cobrar. */
    val esTeaser: Boolean get() = !muestraTienda && !muestraReparto

    // MARK: - Tienda híbrida (A2): «Por pagar» y «Por entregar»

    private val _porPagar = MutableStateFlow<ListaPorPagar?>(null)

    /**
     * Los folios de ahora. null = todavía no se sabe (ni del aparato ni del servidor). `guardadoHaceMin != null` = la lista sale del
     * aparato (sin red), con su edad. `disponible = false` = el servidor dijo que no hay sección: no se pinta aunque haya algo guardado.
     */
    val porPagar: StateFlow<ListaPorPagar?> = _porPagar.asStateFlow()

    private val _errorFolios = MutableStateFlow(false)

    /** No hay lista que enseñar y la lectura falló por algo que no es falta de red: «No se pudieron leer los folios» + «Reintentar». */
    val errorFolios: StateFlow<Boolean> = _errorFolios.asStateFlow()

    private val _leyendoFolios = MutableStateFlow(true)

    /** Primera lectura de folios todavía en curso (ni lista ni error): «Leyendo folios…». */
    val leyendoFolios: StateFlow<Boolean> = _leyendoFolios.asStateFlow()

    private val _busqueda = MutableStateFlow("")

    /** Lo escrito en «Buscar folio o nombre». */
    val busqueda: StateFlow<String> = _busqueda.asStateFlow()

    fun buscarFolio(texto: String) {
        _busqueda.value = texto
        buscarEnAlLlegar(texto)
    }

    // MARK: - «Se prepara al llegar»: «Ya llegó», cambio de total, cancelar y búsqueda en el SERVIDOR
    // Rumbo A (founder, 5-dic): el SERVIDOR es la única verdad del guardado. «Ya llegó» es idempotente por `guardadoId`, así que la
    // caja no recuerda nada entre toques (ni un «por revisar» ni el total confirmado) ni depura la búsqueda por su cuenta.

    private val _coincidenciasAlLlegar = MutableStateFlow<ListaPorPagar?>(null)

    /**
     * Lo que encontró el SERVIDOR con `q` en TODOS los guardados (no sólo los cargados), con su conteo y su cursor. null = sin búsqueda
     * o todavía sin respuesta. La pantalla enseña [guardadosAVer]: lo cargado que coincide nunca se pierde.
     */
    val coincidenciasAlLlegar: StateFlow<ListaPorPagar?> = _coincidenciasAlLlegar.asStateFlow()

    private var trabajoDeBusqueda: kotlinx.coroutines.Job? = null

    /** La `q` con que se leyó [coincidenciasAlLlegar]: una búsqueda distinta la borra al empezar (nunca se enseña la de otra `q`). */
    private var qDeLasCoincidencias: String? = null

    /** Cada texto de 3 o más letras (sin contar espacios ni guiones, como [filtrarFolios]) va al SERVIDOR, aunque algo cargado ya coincida. */
    private fun buscarEnAlLlegar(texto: String) {
        trabajoDeBusqueda?.cancel()
        val q = texto.trim().take(Q_MAXIMO)
        // Sin la sección a la vista no se busca en el SERVIDOR (no hay guardados que buscar).
        if (q.replace("-", "").replace(" ", "").length < 3 || !seccionAlLlegarVisible(_porPagar.value)) {
            _coincidenciasAlLlegar.value = null
            qDeLasCoincidencias = null
            return
        }
        if (q != qDeLasCoincidencias) {
            _coincidenciasAlLlegar.value = null
            qDeLasCoincidencias = null
        }
        trabajoDeBusqueda = viewModelScope.launch {
            delay(ESPERA_BUSQUEDA_MS) // una petición por pausa al teclear, no una por letra
            val leida = leerAlLlegarSeguro(q, null)
            if (_busqueda.value.trim().take(Q_MAXIMO) != q) return@launch
            // Sin respuesta: se queda tal cual lo último que contestó el SERVIDOR para esta MISMA `q` (nunca se borra una coincidencia,
            // Codex r3 #3). Lo que siga viejo unos segundos es inofensivo: su «Ya llegó» lo decide el SERVIDOR.
            if (leida != null) {
                qDeLasCoincidencias = q
                _coincidenciasAlLlegar.value = leida
            }
        }
    }

    private suspend fun leerAlLlegarSeguro(q: String, cursor: String?): ListaPorPagar? = try {
        leerAlLlegar(q, cursor).getOrNull()?.takeIf { it.disponible }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private fun cargarMasCoincidencias() {
        val actual = _coincidenciasAlLlegar.value ?: return
        val cursor = actual.nextCursors.alLlegar ?: return
        if (_cargandoMas.value) return
        val q = qDeLasCoincidencias ?: return
        if (q != _busqueda.value.trim().take(Q_MAXIMO)) return
        _cargandoMas.value = true
        viewModelScope.launch {
            try {
                val pagina = leerAlLlegarSeguro(q, cursor) ?: return@launch
                // Sólo si la búsqueda sigue siendo la misma que la de esta página.
                if (_coincidenciasAlLlegar.value === actual) _coincidenciasAlLlegar.value = sumarGuardados(actual, pagina)
            } finally {
                _cargandoMas.value = false
            }
        }
    }

    /** Un `SinPermiso` del SERVIDOR esconde el botón aunque el rol del aparato diga otra cosa; vuelve al abrir otra vez la pantalla. */
    private var negadoYaLlego = false
    private var negadoYaLlegoPagado = false
    private var negadoCancelar = false

    /** «Ya llegó» = `orders:update` y `payments:create` (como «Cobrar» de un folio). */
    val puedeYaLlego: Boolean get() = permisoActualizar() && permisoCobrar() && !negadoYaLlego

    /** hz:be9ff982:D1: el de uno ya pagado en línea no cobra nada: sólo `orders:update`. */
    val puedeYaLlegoPagado: Boolean get() = permisoActualizar() && !negadoYaLlegoPagado

    /** «Cancelar pedido» = `orders:cancel-unpaid`. */
    val puedeCancelarGuardado: Boolean get() = permisoCancelar() && !negadoCancelar

    /** Permisos 4e-1: «Ya llegó» y «Cancelar pedido» también se ven con el PIN de gerente prendido (lo pide al tocar). */
    val muestraYaLlego: Boolean get() = puedeYaLlego || pinPrendido()
    val muestraCancelarGuardado: Boolean get() = puedeCancelarGuardado || pinPrendido()
    val muestraYaLlegoPagado: Boolean get() = puedeYaLlegoPagado || pinPrendido()

    // MARK: - Permisos 4e-1 (hz:1c2e2347:D7): el PIN del gerente atado al pedido (portado de la TPV, `PorPagarViewModel`, Permisos 4d-2)

    private sealed interface Envio {
        /** La persona tiene el permiso: va sin token, como hoy. */
        data object SinPin : Envio
        data class ConPin(val token: String) : Envio
        /** Canceló, no hay red o cambió la sesión: no sale nada. */
        data object NoMandar : Envio
    }

    private val Envio.token: String? get() = (this as? Envio.ConPin)?.token

    private data class Pin(val persona: String?, val token: String)

    /**
     * El PIN de cada llave (pedido o guardado + acción), sólo en memoria y sólo de quien lo pidió. Se olvida con toda respuesta
     * definitiva; sin respuesta (sin red, 502/504) o con «confirmando el pago» se queda, y el siguiente toque de la MISMA persona lo
     * reusa sin pedir otro PIN (el SERVIDOR no lo gasta dos veces).
     */
    private val pines = mutableMapOf<String, Pin>()

    /**
     * El «Cobrar $90.00» CON el PIN de un gerente que salió sin respuesta, por guardado y de quien lo confirmó: el siguiente «Ya llegó»
     * de ESA persona vuelve a abrir ESE diálogo y, al confirmarlo, su PIN sigue guardado. «No cobrar» o una respuesta definitiva lo
     * olvidan. Sin PIN no se recuerda (el SERVIDOR vuelve a cotizar, como hoy).
     */
    private data class TotalConfirmado(val persona: String?, val cambio: ResultadoYaLlego.CambioDeTotal)
    private val totalesConfirmados = mutableMapOf<String, TotalConfirmado>()

    private fun olvidarPines() {
        pines.clear()
        totalesConfirmados.clear()
    }

    /**
     * ¿Hace falta el PIN de un gerente para [llave]? Un PIN guardado de la misma persona se manda aunque ya tenga el permiso; si no lo
     * tiene, se pide el PIN atado a la llave. Sin red no se pide (se dice). Si la sesión cambió con el teclado abierto, no sale nada.
     */
    private suspend fun autorizar(llave: String, permiso: String, tienePermiso: Boolean, contexto: String): Envio {
        val sello = generacion()
        val quien = persona()
        // Cambió quien usa la caja: los PIN de la anterior no le sirven.
        if (pines.values.any { it.persona != quien } || totalesConfirmados.values.any { it.persona != quien }) olvidarPines()
        pines[llave]?.let { return Envio.ConPin(it.token) }
        if (tienePermiso) return Envio.SinPin
        if (!pinPrendido()) return Envio.NoMandar
        if (_sinConexion.value) {
            _aviso.value = TextosPedidosEnLinea.PIN_SIN_RED
            return Envio.NoMandar
        }
        val token = try {
            pedirPin(permiso, llave, contexto)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo pedir el PIN de $llave: ${e.message}")
            null
        } ?: return Envio.NoMandar
        if (generacion() != sello) {
            olvidarPines()
            return Envio.NoMandar
        }
        pines[llave] = Pin(quien, token)
        return Envio.ConPin(token)
    }

    /** Lo que necesita el PIN de una acción de pedido: su acción (la llave), el permiso que falta y lo que lee el gerente. */
    private class PinDeAccion(val accion: AccionDeFolio, val permiso: String, val tienePermiso: () -> Boolean, val contexto: String)

    private fun pinDeActualizar(accion: AccionDeFolio, folio: String) =
        PinDeAccion(accion, PERMISO_ACTUALIZAR, permisoActualizar, TextosPedidosEnLinea.motivoDeAccion(accion, folio))

    /** El folio que lee el gerente en el teclado (el número del pedido; si no está a la vista, su id). */
    private fun folioDe(orderId: String): String =
        (buscar(orderId) ?: _porPagar.value?.let { l -> (l.porPagar + l.porEntregar).firstOrNull { it.orderId == orderId } })
            ?.orderNumber ?: orderId

    private val _cambioDeTotal = MutableStateFlow<CambioPendiente?>(null)

    /** «Cambió desde la noche: ahora $90.00…»: espera «Cobrar $90.00» o «No cobrar». Nunca se cobra sin que la caja lo confirme. */
    val cambioDeTotal: StateFlow<CambioPendiente?> = _cambioDeTotal.asStateFlow()

    private fun claveDe(g: GuardadoParaCaja) = "guardado:${g.clave}"

    /**
     * Toda salida de «Ya llegó» que no sabe cómo quedó (sin respuesta, la cuenta nació pero no se pudo leer, el cobro no abrió, el
     * cancelar que se volvió «Ya llegó» y no salió): «vuelve a tocar «Ya llegó» o búscalo en «Por pagar»». La caja no guarda nada:
     * tocarlo otra vez es seguro, el SERVIDOR contesta dónde quedó. Si en la espera le quitaron el permiso, se dice eso (Codex r2 #5).
     */
    private fun avisarLlegadaSinConfirmar() {
        // Permisos 4e-1: con el PIN de gerente prendido, otro toque sí sirve (pide el PIN): nunca «Tu puesto ya no puede…».
        _aviso.value = if (muestraYaLlego) TextosPedidosEnLinea.NO_SE_PUDO_CONFIRMAR_LLEGADA else TextosPedidosEnLinea.SIN_PERMISO_YA_LLEGO
    }

    /**
     * Tras «Ya llegó» o cancelar: la página 1 y, si hay búsqueda, otra vez el SERVIDOR (un guardado hallado sólo así no se queda vivo).
     * hz:be9ff982:D1: sin saber cómo quedó, se relee ya con la llave suelta: el aviso pide otro toque, y con el SERVIDOR colgado la relectura tampoco
     * termina. Con cualquier otra respuesta se relee antes de soltarla: el botón no vuelve en uno que ya llegó.
     */
    private suspend fun releerAlLlegar() {
        mutex.withLock { refrescarPorPagar(comoBandeja = false) }
    }

    /**
     * «Ya llegó» de la tarjeta: sin cuerpo. Si el total cambió, el SERVIDOR contesta `CAMBIO_DE_TOTAL` y la caja confirma. Permisos 4e-1:
     * la única excepción es un «Cobrar $X» con PIN que se quedó sin respuesta ([totalesConfirmados]): se vuelve a enseñar ese diálogo.
     * hz:be9ff982:D1: uno ya pagado en línea va por [mandarYaLlegoPagado], que no sabe cobrar.
     */
    fun yaLlego(g: GuardadoParaCaja) {
        g.orderId?.let { return mandarYaLlegoPagado(g, it) }
        // Permisos 4e-1: su «Cobrar $X» con PIN se quedó sin respuesta: ESE diálogo otra vez (lo que la caja ve es lo que se manda).
        totalesConfirmados[g.guardadoId ?: return]?.takeIf { it.persona == persona() }?.let {
            _cambioDeTotal.value = CambioPendiente(g, it.cambio)
            return
        }
        mandarYaLlego(g, cambio = null)
    }

    /**
     * «Cobrar $90.00»: el MISMO «Ya llegó» con el total que vio la caja (el texto `ahora` tal cual) y lo que se quita. Codex r2: sólo si
     * [visto] (la cotización que pintaba el botón) sigue siendo la vigente; si llegó otra antes del toque, no se confirma nada. No se
     * recuerda: si su respuesta se pierde, el siguiente «Ya llegó» va sin cuerpo y el SERVIDOR vuelve a cotizar o dice dónde quedó.
     * Permisos 4e-1: salvo si llevaba el PIN de un gerente ([totalesConfirmados]): ese PIN está atado a ESE total.
     */
    fun cobrarConElTotalNuevo(visto: CambioPendiente) {
        val pendiente = _cambioDeTotal.value ?: return
        if (pendiente != visto) return
        // Codex r4: si en la espera le quitaron el permiso, «Cobrar $X» no haría nada; se dice por qué y se cierra el diálogo.
        if (!muestraYaLlego) {
            _cambioDeTotal.value = null
            _aviso.value = TextosPedidosEnLinea.SIN_PERMISO_YA_LLEGO
            return
        }
        // El diálogo se cierra cuando la petición sale (si el gerente cierra el teclado, se queda para volver a tocar o «No cobrar»).
        mandarYaLlego(pendiente.guardado, pendiente.cambio)
    }

    fun noCobrarElTotalNuevo() {
        _cambioDeTotal.value?.let {
            val id = it.guardado.guardadoId ?: return@let
            totalesConfirmados.remove(id)
            // Permisos 4e-1 (hz:1c2e2347:D7): «No cobrar» olvida también el PIN atado a ESE total (la llave que arma `mandarYaLlego`) (Codex código r1 #2).
            runCatching { LlavesDeAutorizacion.deYaLlego(id, it.cambio.ahora, it.cambio.quitar) }.getOrNull()?.let { llave -> pines.remove(llave) }
        }
        _cambioDeTotal.value = null
    }

    /**
     * Manda «Ya llegó» (nunca se encola: sin red el botón está en gris). Codex r2: UNO a la vez por pantalla ([llaveDeYaLlego]), desde el
     * toque hasta que el cobro del folio se abre o deja su aviso; mientras, todo lo demás de guardados y el «Cobrar» de los folios espera.
     * `true` = el toque se atiende (con el PIN de un gerente, la petición sale cuando lo autoriza).
     */
    private fun mandarYaLlego(g: GuardadoParaCaja, cambio: ResultadoYaLlego.CambioDeTotal?): Boolean {
        val id = g.guardadoId ?: return false
        val clave = llaveDeYaLlego(id)
        if (!muestraYaLlego || _sinConexion.value || hayYaLlegoEnCurso(_ocupados.value) || claveDe(g) in _ocupados.value) return false
        _ocupados.value = _ocupados.value + clave
        viewModelScope.launch {
            var entregada = false
            var sinSaber = false
            try {
                val totalAceptado = cambio?.ahora
                val quitar = cambio?.quitar
                // Permisos 4e-1: el sello ANTES del teclado; con PIN la petición sale con él y su respuesta sólo vale en ESA sesión.
                val sello = generacion()
                var llave: String? = null
                var token: String? = null
                val r = try {
                    // Permisos 4e-1: la llave dentro del mismo try: un total ilegible (no se puede atar el PIN) es «sin respuesta».
                    val deEste = LlavesDeAutorizacion.deYaLlego(id, totalAceptado, quitar)
                    llave = deEste
                    // Sin `orders:update` o `payments:create`: un PIN pedido por el primero que falta sirve para los dos.
                    val permiso = if (!permisoActualizar() || negadoYaLlego) PERMISO_ACTUALIZAR else PERMISO_COBRAR
                    val envio = autorizar(deEste, permiso, puedeYaLlego, motivoDeYaLlego(g, totalAceptado, quitar))
                    if (envio == Envio.NoMandar) return@launch
                    token = envio.token
                    // Ya sale: el diálogo de cambio de total de ESTE guardado ya no aplica (si vuelve a cambiar, vuelve).
                    _cambioDeTotal.value = _cambioDeTotal.value?.takeIf { it.guardado.guardadoId != id }
                    repositorio.yaLlego(id, totalAceptado, quitar, token, sello.takeIf { token != null })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ResultadoYaLlego.SinRespuesta
                }
                // Permisos 4e-1: entró o salió alguien con la petición en camino: su respuesta no se pinta y sus PIN se tiran.
                if (token != null && generacion() != sello) {
                    olvidarPines()
                    releerAlLlegar()
                    return@launch
                }
                // Sin respuesta, el PIN se queda para el siguiente toque; cualquier otra respuesta es definitiva y lo olvida.
                // Permisos 4e-1 (hz:1c2e2347:D7): `Desconocido` se trata EXACTAMENTE como `SinRespuesta`: conserva el PIN y también el total confirmado,
                // para que el siguiente «Ya llegó» reabra ESE diálogo y reuse el token (Codex código r2 #2).
                sinSaber = r == ResultadoYaLlego.SinRespuesta || r == ResultadoYaLlego.Desconocido
                if (!sinSaber) llave?.let { pines.remove(it) }
                if (sinSaber && cambio != null && token != null) {
                    totalesConfirmados[id] = TotalConfirmado(persona(), cambio)
                } else if (!sinSaber) {
                    totalesConfirmados.remove(id)
                }
                entregada = atenderYaLlego(g, r, clave, conPin = token != null)
            } finally {
                if (!entregada) _ocupados.value = _ocupados.value - clave
            }
            if (sinSaber) releerAlLlegar()
        }
        return true
    }

    /** `true` = la llave pasó al cobro del folio, que la suelta al terminar ([abrirCobro] `alTerminar`). */
    private suspend fun atenderYaLlego(g: GuardadoParaCaja, r: ResultadoYaLlego, clave: String, conPin: Boolean): Boolean {
        when (r) {
            is ResultadoYaLlego.Cobrar -> {
                // Permisos 4e-1 (hz:1c2e2347:D7): la cuenta nació con el PIN de un gerente pero esta caja no la cobra (lo dijo el SERVIDOR o
                // le faltan sus permisos propios de cobrar): se queda en «Por pagar» y se dice quién la cobra, nunca «sin confirmar».
                val abreAqui = r.puedeCobrar != false && permisoActualizar() && permisoCobrar()
                if (!abreAqui && (conPin || r.puedeCobrar == false)) {
                    _aviso.value = TextosPedidosEnLinea.loCobraQuienPuede(r.folio)
                    releerAlLlegar()
                    return false
                }
                // Codex r1 #5: este aparato ya abre ese folio (p. ej. un «Cobrar» de su tarjeta): ese cobro sigue, éste no.
                if (r.orderId in _ocupados.value) return false
                // Codex r1 #5: desde ya, la llave del folio (la que mira su «Cobrar»): el folio sale en la lista antes de abrir el cobro.
                // hz:23731050:D2: con su marca de «abriendo», para que ese «Cobrar» diga «Abriendo…» y no quede gris sin texto.
                _ocupados.value = _ocupados.value + setOf(r.orderId, llaveDeAbriendo(r.orderId))
                val pedido = try {
                    // La cuenta ya existe: se cobra como cualquier folio. Primero la página 1 (el latido va: la caja está atendiendo).
                    mutex.withLock {
                        refrescarPorPagar(comoBandeja = true)
                        _porPagar.value?.porPagar?.firstOrNull { it.orderId == r.orderId }
                    } ?: try {
                        repositorio.pedidoEnLinea(r.orderId).getOrNull()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                } finally {
                    // Sin espera entre soltarla y `cobrarFolio`, que la vuelve a tomar en el mismo paso.
                    _ocupados.value = _ocupados.value - setOf(r.orderId, llaveDeAbriendo(r.orderId))
                }
                if (pedido == null) {
                    // La cuenta nació pero no se pudo leer: no se adivina; otro «Ya llegó» vuelve a preguntar y el SERVIDOR dice dónde
                    // quedó.
                    avisarLlegadaSinConfirmar()
                    return false
                }
                // Lo que deje el cobro es de ESTE intento: un aviso heredado no se confunde con uno suyo.
                _aviso.value = null
                abrirFolio(pedido, alTerminar = {
                    _ocupados.value = _ocupados.value - clave
                    val abierto = _cobroAbierto.value
                    val dejado = _aviso.value
                    when {
                        abierto?.orderId == r.orderId -> Unit // se abrió su cobro
                        // Otro cobro ya estaba abierto (o se abrió mientras): la cuenta ya existe y espera en «Por pagar».
                        abierto != null -> _aviso.value = TextosPedidosEnLinea.folioYaEnPorPagar(r.folio)
                        // Codex r2: un aviso que ya dice qué pasa (efectivo por revisar o en cola, ya pagado…) gana; el de sin confirmar
                        // no lo tapa.
                        dejado != null && dejado !in AVISOS_DE_REINTENTO -> Unit
                        // Codex r1 #3 y #5: saldo no leído, sin red, permisos o salida en silencio: el aviso de sin confirmar, nunca el
                        // heredado.
                        else -> avisarLlegadaSinConfirmar()
                    }
                })
                return true
            }
            is ResultadoYaLlego.CambioDeTotal -> {
                _cambioDeTotal.value = CambioPendiente(g, r)
                return false
            }
            else -> {
                if (r == ResultadoYaLlego.SinPermiso) negadoYaLlego = true
                if (r == ResultadoYaLlego.SinRespuesta) avisarLlegadaSinConfirmar() else _aviso.value = textoDeDesenlace(r, g.folio, horaDelServidor())
                if (r != ResultadoYaLlego.SinRespuesta && r != ResultadoYaLlego.Desconocido) releerAlLlegar()
                return false
            }
        }
    }

    /**
     * hz:be9ff982:D1: «Ya llegó» de uno ya pagado en línea: sólo lo manda a prepararse. Su respuesta no tiene un caso «cobrar»
     * ([ResultadoYaLlegoPagado]) y aquí nada abre el cobro. Nunca se encola. Ocupa sólo su renglón: los demás y el «Cobrar» de los folios siguen.
     */
    private fun mandarYaLlegoPagado(g: GuardadoParaCaja, orderId: String) {
        val clave = claveDe(g)
        if (!muestraYaLlegoPagado || _sinConexion.value || hayYaLlegoEnCurso(_ocupados.value) || clave in _ocupados.value) return
        _ocupados.value = _ocupados.value + clave
        viewModelScope.launch {
            var sinSaber = false
            try {
                val sello = generacion()
                val llave = LlavesDeAutorizacion.deFolio(AccionDeFolio.YA_LLEGO, orderId)
                val envio = autorizar(llave, PERMISO_ACTUALIZAR, puedeYaLlegoPagado, TextosPedidosEnLinea.motivoDeAccion(AccionDeFolio.YA_LLEGO, g.folio))
                if (envio == Envio.NoMandar) return@launch
                val token = envio.token
                // Como «Preparar ya»: se apunta ANTES de mandarlo (la respuesta se puede perder). Si su comanda no sale, esta caja lo dice.
                llegoAqui(g)
                val r = try {
                    repositorio.yaLlegoPagado(orderId, token, sello.takeIf { token != null })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ResultadoYaLlegoPagado.SinRespuesta
                }
                // Sin saber cómo quedó, pudo haber entrado. Un «no» a la persona tampoco dice nada del pedido: el toque de antes, sin respuesta, pudo
                // entrar. Cualquier otra respuesta que no lo mandó a preparar lo desapunta.
                sinSaber = r == ResultadoYaLlegoPagado.SinRespuesta || r == ResultadoYaLlegoPagado.Desconocido
                val noALaPersona = r == ResultadoYaLlegoPagado.SinPermiso || r is ResultadoYaLlegoPagado.NoSirveElPin
                if (r == ResultadoYaLlegoPagado.Entregar) quedoRegistrada(orderId) else if (!sinSaber && !noALaPersona) noSeAdelanto(orderId)
                // Permisos 4e-1: entró o salió alguien con la petición en camino: su respuesta no se pinta y sus PIN se tiran.
                if (token != null && generacion() != sello) {
                    olvidarPines()
                    releerAlLlegar()
                    return@launch
                }
                // Sin saber cómo quedó, o con el banco todavía confirmando, el siguiente toque reusa el PIN; lo demás es definitivo y lo olvida.
                if (!sinSaber && r != ResultadoYaLlegoPagado.ConfirmandoPago) pines.remove(llave)
                if (r == ResultadoYaLlegoPagado.SinPermiso) negadoYaLlegoPagado = true
                _aviso.value = textoDelPagado(r, g.folio, conPin = pinPrendido())
                // El vigilante es el que saca su comanda: que no espere al siguiente compás.
                sondearFoliosDelVigilante()
                if (!sinSaber) releerAlLlegar()
            } finally {
                _ocupados.value = _ocupados.value - clave
            }
            if (sinSaber) releerAlLlegar()
        }
    }

    /** «Cancelar pedido» (sin dinero: el guardado no tiene cuenta). Sólo el SERVIDOR sabe si la clienta ya había llegado. */
    fun cancelarGuardado(g: GuardadoParaCaja) {
        val id = g.guardadoId ?: return
        val clave = claveDe(g)
        if (!muestraCancelarGuardado || _sinConexion.value || clave in _ocupados.value || hayYaLlegoEnCurso(_ocupados.value)) return
        _ocupados.value = _ocupados.value + clave
        viewModelScope.launch {
            var yaLlegoACaja = false
            var sinSaber = false
            try {
                // Permisos 4e-1: sin `orders:cancel-unpaid`, el PIN de un gerente atado a ESTE guardado.
                val sello = generacion()
                val llave = LlavesDeAutorizacion.deGuardado(id)
                val envio = autorizar(llave, PERMISO_CANCELAR, puedeCancelarGuardado, TextosPedidosEnLinea.motivoDeCancelarPedido(g.folio))
                if (envio == Envio.NoMandar) return@launch
                val token = envio.token
                val r = try {
                    repositorio.cancelarGuardado(id, token, sello.takeIf { token != null })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ResultadoCancelarGuardado.SIN_RESPUESTA
                }
                if (token != null && generacion() != sello) {
                    olvidarPines()
                    releerAlLlegar()
                    return@launch
                }
                sinSaber = r == ResultadoCancelarGuardado.SIN_RESPUESTA
                if (!sinSaber) pines.remove(llave)
                // Con permisos de cobro se sigue tras soltar la llave: «Ya llegó» usa la misma.
                yaLlegoACaja = r == ResultadoCancelarGuardado.YA_LLEGO && puedeYaLlego
                if (!yaLlegoACaja) atenderCancelar(r, g)
            } finally {
                _ocupados.value = _ocupados.value - clave
            }
            if (sinSaber) releerAlLlegar()
            // Ya había llegado a caja: el «Ya llegó» del MISMO guardado (sin cuerpo) dice dónde quedó (sigue su fila). Si no sale (se fue
            // la red), el aviso de sin confirmar, como un «Ya llegó» sin respuesta.
            if (yaLlegoACaja && !mandarYaLlego(g, cambio = null)) avisarLlegadaSinConfirmar()
        }
    }

    private suspend fun atenderCancelar(r: ResultadoCancelarGuardado, g: GuardadoParaCaja) {
        if (r == ResultadoCancelarGuardado.SIN_PERMISO) negadoCancelar = true
        _aviso.value = when (r) {
            ResultadoCancelarGuardado.YA_LLEGO -> TextosPedidosEnLinea.yaLlegoComoFolio(g.folio)
            ResultadoCancelarGuardado.CANCELADO -> TextosPedidosEnLinea.CANCELADO
            ResultadoCancelarGuardado.CANCELADO_POR_CLIENTA -> TextosPedidosEnLinea.CLIENTA_YA_CANCELO
            ResultadoCancelarGuardado.VENCIDO -> TextosPedidosEnLinea.GUARDADO_YA_VENCIO
            ResultadoCancelarGuardado.YA_NO_ESTA -> TextosPedidosEnLinea.YA_NO_ESTA_EN_LA_LISTA
            ResultadoCancelarGuardado.SIN_PERMISO -> TextosPedidosEnLinea.SIN_PERMISO_CANCELAR_GUARDADO
            ResultadoCancelarGuardado.SIN_RESPUESTA -> TextosPedidosEnLinea.NO_SE_PUDO_CONFIRMAR_CANCELACION
            ResultadoCancelarGuardado.NO_SIRVE_EL_PIN -> TextosPedidosEnLinea.PIN_YA_NO_SIRVE
            else -> TextosPedidosEnLinea.NO_SE_PUDO_CANCELAR
        }
        if (r != ResultadoCancelarGuardado.SIN_RESPUESTA) releerAlLlegar()
    }

    private val _cobradosEnElAparato = MutableStateFlow<Map<String, Long>>(emptyMap())

    /**
     * A3: los folios de «Por pagar» con un efectivo de ESTE aparato en la cola (se sube solo al volver la red) -> lo cobrado, en
     * centavos (`amountCents` de la cola). La pantalla los pinta en «Por entregar» con «Pagado en efectivo $X» y «Cobro en efectivo
     * guardado…» ([conLoCobradoEnElAparato]) sin esperar a la red: nadie los cobra dos veces. «Por revisar» no cuenta: no se sube
     * solo y su «Cobrar» ya dice que lo resuelve un gerente.
     */
    val cobradosEnElAparato: StateFlow<Map<String, Long>> = _cobradosEnElAparato.asStateFlow()

    private val _cobradosConTarjeta = MutableStateFlow<Map<String, Long>>(emptyMap())

    /**
     * A5 (Codex fase 3-4 r1 #1): los folios de «Por pagar» que ESTE aparato ya cobró con tarjeta y la lista todavía no cuenta (la red se
     * cayó antes de releer, o la lista es la guardada) -> lo cobrado. Igual que el efectivo en cola: la pantalla los pinta en «Por
     * entregar» («Pagado con tarjeta $X») y «Cobrar» se niega.
     */
    val cobradosConTarjeta: StateFlow<Map<String, Long>> = _cobradosConTarjeta.asStateFlow()

    /**
     * Una sola lectura de la cola del aparato (no una por folio). Corre ANTES de tocar la red (al abrir con lo guardado, al cerrar un
     * cobro y al empezar cada lectura de folios) y otra vez después: con el WiFi «conectado sin datos» la red tarda, y lo cobrado ya
     * tiene que verse en «Por entregar».
     */
    private suspend fun releerCobradosEnElAparato() {
        val lista = _porPagar.value
        val folios = lista?.porPagar.orEmpty().map { it.orderId }.toSet()
        try {
            val venue = venueActual()
            val positivos = cobrosConTarjeta(venue).filter { it.cobrado && it.orderId != null }
                .associate { it.orderId!! to (it.amountCents ?: 0).toLong() }
            _cobradosConTarjeta.value = cobradosConTarjetaEnLaLista(foliosConTarjeta.marcasDe(venue), positivos, lista)
        } catch (e: Exception) {
            // No se pudo leer la marca: lo último que se supo se queda, y «Cobrar» vuelve a revisar (y no abre otro cobro).
            Log.w(TAG, "No se pudieron leer los folios cobrados con tarjeta: ${e.message}")
        }
        val enCola = try {
            efectivoEnCola()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // No se pudo leer la cola: lo último que se supo se queda, y «Cobrar» vuelve a revisar (y no abre otro cobro).
            Log.w(TAG, "No se pudo leer la cola de efectivo: ${e.message}")
            return
        }
        _cobradosEnElAparato.value = enCola.filterKeys { it in folios }
    }

    /** Páginas extra por sección (`toPay` / `toDeliver`) traídas con «Cargar más»; cada lectura las vuelve a recorrer. */
    private val paginasExtraFolios = mutableMapOf(SECCION_POR_PAGAR to 0, SECCION_POR_ENTREGAR to 0, SECCION_AL_LLEGAR to 0)

    /** Cuándo (reloj del aparato) salió la lista que se enseña: para decir «de hace N min» si después se cae la red. */
    private var leidoEnMs = 0L

    /**
     * Al abrir la pantalla: lo guardado primero (sin red sale de ahí, con su edad) y una lectura con red. Lo guardado nunca pisa una
     * respuesta del servidor ni vuelve después de que el servidor dijo «no disponible» (m2 de A1).
     */
    suspend fun descubrirPorPagar() {
        // Al volver a abrir la pantalla, el SERVIDOR vuelve a decidir si este puesto puede «Ya llegó» y «Cancelar pedido».
        negadoYaLlego = false
        negadoYaLlegoPagado = false
        negadoCancelar = false
        if (_porPagar.value == null) {
            val guardada = try {
                foliosGuardados()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (_porPagar.value == null && guardada != null) {
                _porPagar.value = guardada
                // R101: lo escondido vuelve con la copia: tras reiniciar no regresan botones de acciones ya hechas.
                _ocultos.value = guardada.ocultos + _ocultos.value
                leidoEnMs = ahoraMs() - (guardada.guardadoHaceMin ?: 0L) * 60_000
            }
        }
        soltarMarcasDeFoliosConLaCopia() // R104: al abrir, contra la copia en disco
        releerCobradosEnElAparato() // antes de la red: lo cobrado aquí sin subir ya va en «Por entregar»
        mutex.withLock { refrescarPorPagar(comoBandeja = false) }
    }

    fun reintentarFolios() {
        viewModelScope.launch { mutex.withLock { refrescarPorPagar(comoBandeja = false) } }
    }

    /**
     * La lista de folios con sus páginas extra. La falla de una lectura nunca borra lo último que se vio. El latido sólo sale si la
     * pantalla es la bandeja visible Y la persona cobra (`payments:create`): el servidor lo vuelve a comprobar.
     */
    private suspend fun refrescarPorPagar(comoBandeja: Boolean) {
        // Codex r1 #6: con una búsqueda activa, cada lectura también la repite (un guardado que otra caja convirtió sale de ahí).
        buscarEnAlLlegar(_busqueda.value)
        // R105 (c): una lectura nueva corta el recorrido de páginas extra de la anterior (y su resultado ya no se publica).
        val generacion = ++generacionDeFolios
        trabajoDeExtras?.cancel()
        trabajoDeExtras = null
        releerCobradosEnElAparato() // antes de la red, y otra vez al final con la lista nueva
        val primera = try {
            leerPorPagar(comoBandeja && permisoCobrar(), null, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        // R102: una respuesta más vieja que la copia guardada (otra lectura pedida después ya la dejó) no mueve nada en memoria.
        if (primera.getOrNull()?.masViejaQueLaCopia == true) {
            Log.d(TAG, "«Por pagar»: respuesta más vieja que la copia guardada; se queda la lista de ahora")
            alinearConLaCopia()
            releerCobradosEnElAparato()
            _leyendoFolios.value = false
            return
        }
        primera.onSuccess { lista ->
            // R2-6: esta lectura salió después del «confirmando»: ya dice dónde quedó el pedido.
            if (confirmandoFolio.entries.removeAll { (_, antes) -> generacion > antes }) _cobrandoEnOtraCaja.value = confirmandoFolio.keys.toSet()
            // R105 (c) (Codex r7 #1): la página 1 se publica YA, sin esperar a las extras (un folio nuevo por cobrar no espera a una
            // página de «Por entregar»). Lo que ya se veía de las extras se conserva mientras se releen aparte (regla A2).
            val previa = _porPagar.value
            val conExtras = lista.disponible && SECCIONES.any { (paginasExtraFolios[it] ?: 0) > 0 && cursorDe(lista, it) != null }
            var actual = lista
            if (conExtras) {
                for (seccion in SECCIONES) {
                    if ((paginasExtraFolios[seccion] ?: 0) > 0 && cursorDe(lista, seccion) != null) {
                        actual = conservarLoQueSeVeia(actual, previa, seccion)
                    }
                }
            }
            _porPagar.value = actual
            _errorFolios.value = false
            if (!conExtras) leidoEnMs = ahoraMs()
            // R104: tras guardar la copia, se mira la copia EN DISCO (no esta lista con sus páginas extra) y se sueltan las marcas de
            // folios que ella ya cuenta.
            if (lista.disponible && lista.copiaGuardada) soltarMarcasDeFoliosConLaCopia()
            // Codex r2 #3: lo escondido tras una acción se poda en cuanto el SERVIDOR lo trae distinto (o ya no lo trae).
            if (lista.disponible) _ocultos.value = ocultosQueSiguen(_ocultos.value, actual)
            // Las extras van en su propio trabajo, FUERA del candado de la pantalla: «Reintentar» nunca espera detrás de ellas.
            if (conExtras) trabajoDeExtras = viewModelScope.launch { recorrerExtras(lista, previa, generacion) }
        }.onFailure {
            Log.d(TAG, "«Por pagar» sin respuesta: ${it.message}")
            // W-1: la última palabra que se enseña es la más nueva entre esta lista y la copia guardada (la que usa «Cobrar» sin red).
            alinearConLaCopia()
            val actual = _porPagar.value
            if (it is IOException) {
                _sinConexion.value = true
                // Sin red no es un error de lectura: el aviso de sin conexión y el de «no se pudieron leer» nunca van juntos.
                _errorFolios.value = false
                // Se conserva la última lista, diciendo qué tan vieja es.
                if (actual != null && actual.disponible) {
                    _porPagar.value = actual.copy(guardadoHaceMin = ((ahoraMs() - leidoEnMs) / 60_000).coerceAtLeast(0))
                }
            } else if (actual != null) {
                _noSePudoLeer.value = true
            } else {
                _errorFolios.value = true
            }
        }
        releerCobradosEnElAparato()
        _leyendoFolios.value = false
    }

    /**
     * 🔴 W-1 (full-testing, 10-nov, caso WSD8D): la pantalla y el vigilante leen «Por pagar» del MISMO repositorio, pero sólo las lecturas
     * de la pantalla cambian esta lista; las del vigilante dejan la copia guardada, que es la que «Cobrar» usa sin red (R104). Tras un saldo
     * parcial el vigilante leyó «faltan $54», se cayó la red y la tarjeta seguía diciendo «$297» mientras «Cobrar» pedía $54.
     *
     * Rediseño tras Codex r2 (regla de parada): UNA sola foto de la copia guardada decide, juntas, la tarjeta, las marcas y el saldo que
     * cobra «Cobrar» sin red. [alinearConLaCopia] la lee una vez y devuelve esa misma foto:
     * - si es MÁS NUEVA (número de lectura R102) que la lista de la pantalla, la pantalla pasa a ella, como una lectura buena (conserva lo
     *   visto de las páginas extra, poda lo escondido, conserva su edad) y el recorrido de extras de una lectura anterior ya no publica
     *   (r2 #2). Un «no disponible» del SERVIDOR no lo revive (r1 #2). Si una lectura publicó mientras tanto, gana ella (`compareAndSet`);
     * - SIEMPRE suelta contra ella las marcas que ya cuenta (R104), aunque no sea más nueva: una marca que nació después de la lectura
     *   (r2 #3) también se suelta.
     * ponytail: con red, una lectura del vigilante más nueva se ve hasta la siguiente lectura de aquí (≤ 10 s y al cerrar cada cobro); con
     * red «Cobrar» cobra el saldo del servidor, no el de la lista.
     */
    private suspend fun alinearConLaCopia(): ListaPorPagar? {
        // Codex r3 #1: la foto lleva la sucursal con que se leyó; si cambió mientras se leía, no publica, no suelta marcas ni cobra.
        // Sin sucursal conocida (pruebas sin sesión) no hay cambio que vigilar; las marcas, como siempre, sólo se sueltan con sucursal.
        val sucursal = venueActual()
        val copia = try {
            foliosGuardados()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return null
        if (venueActual() != sucursal) return null
        val actual = _porPagar.value
        if (actual == null && copia.disponible) {
            // Codex r6 #1: la pantalla todavía no enseña nada (al abrir no había copia) y el vigilante ya guardó una: se hidrata con ella,
            // como `descubrirPorPagar` (con lo escondido que trae). Una respuesta del servidor que llegue mientras, gana.
            if (_porPagar.compareAndSet(null, copia)) {
                _ocultos.value = copia.ocultos + _ocultos.value
                leidoEnMs = ahoraMs() - (copia.guardadoHaceMin ?: 0L) * 60_000
            }
        } else if (actual != null && actual.disponible && copia.disponible && copia.numero > actual.numero) {
            var nueva = copia
            for (seccion in SECCIONES) {
                if ((paginasExtraFolios[seccion] ?: 0) > 0 && cursorDe(copia, seccion) != null) nueva = conservarLoQueSeVeia(nueva, actual, seccion)
            }
            // Sin el candado de la pantalla (también lo llama «Cobrar»): si una lectura publicó mientras tanto, gana ella.
            if (_porPagar.compareAndSet(actual, nueva)) {
                generacionDeFolios++
                trabajoDeExtras?.cancel()
                trabajoDeExtras = null
                // La edad es la de la copia: «(de hace N min)» sigue diciendo la verdad.
                leidoEnMs = ahoraMs() - (copia.guardadoHaceMin ?: 0L) * 60_000
                _ocultos.value = ocultosQueSiguen(_ocultos.value, nueva)
            }
        }
        soltarMarcasDeFoliosConLaCopia(copia, sucursal)
        return copia
    }

    private fun cursorDe(lista: ListaPorPagar, seccion: String) = when (seccion) {
        SECCION_POR_PAGAR -> lista.nextCursors.toPay
        SECCION_AL_LLEGAR -> lista.nextCursors.alLlegar
        else -> lista.nextCursors.toDeliver
    }

    /** R105 (c): cada lectura de página 1 lleva su número; el recorrido de extras de una lectura vieja no publica nada. */
    private var generacionDeFolios = 0L

    /** El recorrido de páginas extra en curso (fuera de [mutex]); una lectura nueva lo cancela. */
    private var trabajoDeExtras: kotlinx.coroutines.Job? = null

    /**
     * R105 (c): las páginas extra de [primera], cada una con su plazo total (el del repositorio). Termina publicando la lista completa;
     * si una falla, conserva lo que ya se veía de esa sección (A5 #4) y lo dice, sin dar la lectura por buena. Nunca suelta marcas: eso
     * sólo lo hace la copia guardada (R104).
     */
    private suspend fun recorrerExtras(primera: ListaPorPagar, previa: ListaPorPagar?, generacion: Long) {
        var actual = primera
        var fallo: Throwable? = null
        for (seccion in SECCIONES) {
            var pagina = 0
            while (pagina < (paginasExtraFolios[seccion] ?: 0)) {
                val cursor = cursorDe(actual, seccion) ?: break
                val siguiente = try {
                    leerPorPagar(false, seccion, cursor)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
                val leida = siguiente.getOrNull()
                if (leida == null) {
                    fallo = siguiente.exceptionOrNull()
                    actual = conservarLoQueSeVeia(actual, previa, seccion)
                    break
                }
                actual = sumarPagina(actual, leida, seccion)
                pagina++
            }
        }
        if (generacion != generacionDeFolios) return // ya publicó una lectura más nueva
        _porPagar.value = actual
        val falloDePagina = fallo
        if (falloDePagina == null) {
            leidoEnMs = ahoraMs()
        } else {
            Log.d(TAG, "«Por pagar» incompleto: ${falloDePagina.message}")
            if (falloDePagina is IOException) _sinConexion.value = true else _noSePudoLeer.value = true
        }
        _ocultos.value = ocultosQueSiguen(_ocultos.value, actual)
        releerCobradosEnElAparato()
    }

    /**
     * 🔴 R104, la ÚNICA puerta para soltar la marca de un FOLIO: la copia guardada EN DISCO del negocio de ahora (lo que «Cobrar» usa
     * sin red) ya cuenta el pago ([tarjetasConfirmadasPorLaCopia]). Corre tras guardar una copia y al abrir la pantalla. Nada en
     * memoria, ninguna página extra y ninguna Bandeja suelta la marca de un folio.
     */
    private suspend fun soltarMarcasDeFoliosConLaCopia(dada: ListaPorPagar? = null, sucursalDeLaCopia: String? = null) {
        // La sucursal se toma ANTES de leer la copia (o es la con que se leyó la foto [dada]) y se vuelve a mirar después.
        val venue = (if (dada != null) sucursalDeLaCopia else venueActual()) ?: return
        try {
            val copia = dada ?: foliosGuardados() ?: return
            if (venueActual() != venue) return
            foliosConTarjeta.olvidar(tarjetasConfirmadasPorLaCopia(foliosConTarjeta.marcas(), venue, copia))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo revisar la copia guardada para soltar marcas: ${e.message}")
        }
    }

    /**
     * R101: la Bandeja es la fuente del «Cobrar» de «Mi equipo» y no tiene copia guardada: su lista en memoria (`_secciones`) cambia en
     * este mismo paso. Sólo suelta marcas de «Mi equipo» y sólo con una lectura 2xx, completa y del negocio de ahora.
     */
    private fun soltarMarcasDeMiEquipo(venueDeLaLectura: String?, vistos: List<OnlineOrder>) {
        val venue = venueDeLaLectura ?: return
        if (venueActual() != venue) return
        try {
            // D14: la de fuera de la bandeja no: pudo ser de un folio, y la de un folio sólo la suelta la copia (R104) o sus 24 h.
            val deMiEquipo = foliosConTarjeta.marcas().filter { !it.esFolio && !it.fueraDeLaBandeja }
            foliosConTarjeta.olvidar(tarjetasConfirmadas(deMiEquipo, venue, vistos, null))
        } catch (e: Exception) {
            Log.w(TAG, "No se pudieron soltar los cobros con tarjeta ya confirmados: ${e.message}")
        }
    }

    /**
     * A5 (#4): una página extra de [seccion] no llegó. Lo que [previa] enseñaba de esa sección y la lectura nueva no trae (en ninguna
     * de las dos secciones) se queda, con el cursor de entonces: así «Cargar más» no vuelve a ofrecer lo que ya se ve.
     */
    private fun conservarLoQueSeVeia(nueva: ListaPorPagar, previa: ListaPorPagar?, seccion: String): ListaPorPagar {
        if (previa == null || !previa.disponible) return nueva
        if (seccion == SECCION_AL_LLEGAR) {
            val guardados = nueva.alLlegar.map { it.clave }.toSet()
            // hz:be9ff982:D1: el pagado que mientras tanto llegó ya viene en «Por entregar»: no se queda también aquí.
            val llegaron = nueva.porEntregar.map { it.orderId }.toSet()
            return nueva.copy(
                alLlegar = nueva.alLlegar + previa.alLlegar.filter { it.clave !in guardados && it.orderId !in llegaron },
                nextCursors = nueva.nextCursors.copy(alLlegar = previa.nextCursors.alLlegar),
            )
        }
        val vistos = (nueva.porPagar + nueva.porEntregar).map { it.orderId }.toSet()
        return if (seccion == SECCION_POR_PAGAR) {
            nueva.copy(
                porPagar = nueva.porPagar + previa.porPagar.filter { it.orderId !in vistos },
                nextCursors = nueva.nextCursors.copy(toPay = previa.nextCursors.toPay),
            )
        } else {
            nueva.copy(
                porEntregar = nueva.porEntregar + previa.porEntregar.filter { it.orderId !in vistos },
                nextCursors = nueva.nextCursors.copy(toDeliver = previa.nextCursors.toDeliver),
            )
        }
    }

    /** La página extra de UNA sección: la otra viene vacía y no se toca. */
    private fun sumarPagina(actual: ListaPorPagar, pagina: ListaPorPagar, seccion: String) =
        if (seccion == SECCION_AL_LLEGAR) {
            sumarGuardados(actual, pagina)
        } else if (seccion == SECCION_POR_PAGAR) {
            actual.copy(
                porPagar = (actual.porPagar + pagina.porPagar).distinctBy { it.orderId },
                nextCursors = actual.nextCursors.copy(toPay = pagina.nextCursors.toPay),
                counts = actual.counts.copy(toPay = pagina.counts.toPay),
            )
        } else {
            actual.copy(
                porEntregar = (actual.porEntregar + pagina.porEntregar).distinctBy { it.orderId },
                nextCursors = actual.nextCursors.copy(toDeliver = pagina.nextCursors.toDeliver),
                counts = actual.counts.copy(toDeliver = pagina.counts.toDeliver, enEspera = pagina.counts.enEspera),
            )
        }

    /** Una página más de guardados: sin repetir renglón (`clave`), con el cursor y los conteos de esa página. */
    private fun sumarGuardados(actual: ListaPorPagar, pagina: ListaPorPagar) = actual.copy(
        alLlegar = (actual.alLlegar + pagina.alLlegar).distinctBy { it.clave },
        nextCursors = actual.nextCursors.copy(alLlegar = pagina.nextCursors.alLlegar),
        counts = actual.counts.copy(alLlegar = pagina.counts.alLlegar, alLlegarCoincidencias = pagina.counts.alLlegarCoincidencias),
    )

    /** «Cargar más» de una sección de folios ([SECCION_POR_PAGAR], [SECCION_POR_ENTREGAR] o [SECCION_AL_LLEGAR]). */
    fun cargarMasFolios(seccion: String) {
        // Con una búsqueda a la vista, «Cargar más» de «Se prepara al llegar» sigue la búsqueda del SERVIDOR (misma `q`, su cursor).
        if (seccion == SECCION_AL_LLEGAR && _coincidenciasAlLlegar.value != null) return cargarMasCoincidencias()
        val lista = _porPagar.value ?: return
        if (cursorDe(lista, seccion) == null || _cargandoMas.value) return
        _cargandoMas.value = true
        viewModelScope.launch {
            try {
                paginasExtraFolios[seccion] = (paginasExtraFolios[seccion] ?: 0) + 1
                mutex.withLock { refrescarPorPagar(comoBandeja = false) }
                // «Cargar más» sigue ocupado hasta que llegue la página (o la corte su plazo o una lectura nueva), sin tomar el candado.
                trabajoDeExtras?.join()
            } finally {
                _cargandoMas.value = false
            }
        }
    }

    /** «Entregado» de un folio: el servidor lo cierra y el aviso dice a quién se le entregó. */
    fun entregarFolio(pedido: OnlineOrder) = ejecutar(
        pedido.orderId, muestraAccionesDePedido, textoExito = TextosPedidosEnLinea.folioEntregado(pedido.orderNumber, pedido.customerName),
        huella = huellaDe(_porPagar.value, pedido.orderId),
        pin = pinDeActualizar(AccionDeFolio.ENTREGADO, pedido.orderNumber),
    ) { token, sello -> repositorio.delivered(pedido.orderId, token, sello) }

    /**
     * hz:a5bfc2b4:D1: «Preparar ya» uno pagado que espera la hora de su salida: el SERVIDOR lo suelta y su comanda la saca el vigilante de una
     * lectura fresca (`comandasPorImprimir`), por eso se le despierta. Con el PIN de un gerente, ese PIN no se guarda para la comanda: sólo vale
     * para adelantarlo. No se esconde: se ve ya suelto, con los que toca entregar, aunque la lista lo siga trayendo esperando. Se apunta ANTES de
     * mandarlo: si su comanda no sale, esta caja lo dice aunque la respuesta se haya perdido. Si contesta que no, se desapunta.
     */
    fun prepararYa(pedido: OnlineOrder) = ejecutar(
        pedido.orderId, muestraAccionesDePedido, textoExito = TextosPedidosEnLinea.sePrepara(pedido.orderNumber),
        huella = huellaDe(_porPagar.value, pedido.orderId),
        quedo = { resultado ->
            when (resultado) {
                AccionResultado.Hecho -> OnlineOrderStatus.ACCEPTED
                is AccionResultado.YaNoDisponible -> resultado.status.takeIf { it == OnlineOrderStatus.READY }
                else -> null
            }
        },
        textoYaNoDisponible = { estado ->
            when (estado) {
                OnlineOrderStatus.READY -> TextosPedidosEnLinea.abiertoEnPorEntregar(pedido.orderNumber)
                OnlineOrderStatus.COMPLETED -> TextosPedidosEnLinea.YA_SE_ENTREGO
                else -> TextosPedidosEnLinea.YA_NO_DISPONIBLE
            }
        },
        alResponder = sondearFoliosDelVigilante,
        pin = pinDeActualizar(AccionDeFolio.PREPARAR, pedido.orderNumber),
    ) { token, sello ->
        adelantadoAqui(pedido)
        repositorio.prepararYa(pedido.orderId, token, sello).also { if (dijoQueNo(it)) noSeAdelanto(pedido.orderId) }
    }

    private val _ocultos = MutableStateFlow<Map<String, HuellaDeFolio>>(emptyMap())

    /**
     * R100 (Codex r2 #3): folios con una acción ya confirmada («Listo», «Entregado», «Cancelar folio») -> su huella de ANTES. La pantalla
     * los esconde mientras la lista los traiga igual ([sinLosYaAtendidos]); una lectura buena que los trae distintos los suelta. El que se
     * adelantó con «Preparar ya» va aquí mismo, pero se ve ([HuellaDeFolio.quedo]).
     */
    val ocultos: StateFlow<Map<String, HuellaDeFolio>> = _ocultos.asStateFlow()

    /** Páginas extra de «Rappi · por cobrar» cargadas con «Cargar más»; cada lectura las vuelve a recorrer. */
    private var paginasExtraPorCobrar = 0

    private val mutex = Mutex()

    /** Cuántas páginas extra de activos se cargaron con «Cargar más»; cada lectura las vuelve a recorrer para no tirarlas. */
    private var paginasExtra = 0

    /**
     * Lo llama la pantalla mientras está a la vista (`repeatOnLifecycle(STARTED)`): lee la bandeja y repite cada
     * [INTERVALO_MS]. Se cancela al cerrarla o con la app en segundo plano.
     */
    suspend fun mientrasSeVe() {
        paginasExtra = 0
        // Rumbo A: nada que reponer; un «Ya llegó» sin confirmar no resucita (la tarjeta sigue con su botón, o el folio ya está en
        // «Por pagar»).
        _aviso.value = null
        while (true) {
            // Sólo este ciclo (pantalla a la vista) manda la cabecera de latido, y sólo si la ventana se ve (R13).
            refrescar(comoBandeja = ventanaALaVista.value)
            delay(INTERVALO_MS)
        }
    }

    /**
     * Al abrir la pantalla, aunque sea teaser: la lista del aparato primero (sin red sale de ahí) y una lectura con red. Así un
     * negocio con el plan vencido y sin nada guardado en ESTE aparato descubre sus pedidos de reparto por cobrar (Codex plan r1 #4).
     */
    suspend fun descubrirPorCobrar() {
        if (_porCobrar.value == null) {
            val guardada = try {
                porCobrarGuardado()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (_porCobrar.value == null) _porCobrar.value = guardada
        }
        mutex.withLock { refrescarPorCobrar(forzar = true) }
    }

    /** Una lectura de la bandeja. Una a la vez: la del latido y la de después de una acción no se pisan. */
    suspend fun refrescar(comoBandeja: Boolean = false, imprimirPendientes: Boolean = true) = mutex.withLock {
        refrescarPorCobrar()
        // Sólo reparto (sin tienda web): no se lee la bandeja web (un 403 de plan pintaría «No se pudo leer la bandeja»).
        if (!muestraTienda) {
            _cargando.value = false
            return@withLock
        }
        val estaLectura = ++lecturasIniciadas
        val venueDeLaLectura = venueActual()
        val primera = try {
            // D662: «se ve» se lee en CADA consulta (la ventana pudo minimizarse mientras se esperaba el candado).
            repositorio.inbox("all", comoBandeja && ventanaALaVista.value, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        primera.onSuccess { inbox ->
            _desfaseDelServidorMs.value = inbox.serverTime.toEpochMilli() - ahoraMs()
            var ordenes = inbox.orders
            var cursor = inbox.nextCursor
            var pagina = 0
            var completa = true
            while (pagina < paginasExtra && cursor != null) {
                val siguiente = try {
                    repositorio.inbox("active", comoBandeja && ventanaALaVista.value, cursor)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }.getOrNull()
                if (siguiente == null) {
                    completa = false
                    break
                }
                ordenes = (ordenes + siguiente.orders).distinctBy { it.orderId }
                cursor = siguiente.nextCursor
                pagina++
            }
            val leidos = ordenes.filter { it.status == OnlineOrderStatus.PENDING_ACCEPTANCE }
            // Una lectura EXITOSA que salió DESPUÉS del 409 y ya no lo trae confirmando (o ya no por aceptar) libera «Aceptar».
            confirmando.entries.removeAll { (id, ultimaDeAntes) ->
                estaLectura > ultimaDeAntes && leidos.none { it.orderId == id && it.cardStatus == "CONFIRMING" }
            }
            // La que ya iba en el aire trae una foto de antes del 409: no le devuelve «Aceptar» ni el texto de antes.
            val pendientes = leidos.map { if (it.orderId in confirmando) it.copy(cardStatus = "CONFIRMING") else it }
            _secciones.value = SeccionesBandeja(
                porAceptar = pendientes,
                // Un folio pagado vive en «Por entregar»: aquí sólo lo que acepta el equipo (o un servidor viejo que no lo dice).
                enPreparacion = ordenes.filter { it.status == OnlineOrderStatus.ACCEPTED && it.requiresAcceptance != false },
                // R98: un folio READY sigue en «Por entregar» (con su «Listo» y sólo «Entregado»): aquí tampoco se repite.
                listos = ordenes.filter { it.status == OnlineOrderStatus.READY && it.requiresAcceptance != false },
                hoy = ordenes.filter { it.status !in ABIERTOS },
            )
            // R101: la Bandeja es la fuente del «Cobrar» de «Mi equipo» (no tiene copia guardada: `_secciones` acaba de cambiar), así
            // que sólo suelta marcas de «Mi equipo». Nunca las de un folio, aunque el folio también salga aquí: su fuente es «Por pagar».
            if (completa) soltarMarcasDeMiEquipo(venueDeLaLectura, ordenes)
            _hayMas.value = cursor != null
            _hoyRecortado.value = inbox.truncated
            inbox.autoPaused?.let { _pausadaSola.value = it } // sin `store` en la respuesta se conserva lo último (Codex p2-r7 #3)
            _sinConexion.value = false
            _leyoAlgunaVez.value = true
            _noSePudoLeer.value = false
            // Mientras la pantalla se ve, cada lectura saca la comanda de lo aceptado que aún nadie imprimió.
            if (imprimirPendientes) ordenes.filter { it.needsPrint && it.status in IMPRIMIBLES }.forEach { imprimir(it) }
        }.onFailure {
            // Se conserva la última lista. «Sin conexión» sólo si de verdad no hay red: un 403 o un JSON roto no lo son.
            Log.d(TAG, "Bandeja sin respuesta: ${it.message}")
            if (it is IOException) {
                _sinConexion.value = true
                _noSePudoLeer.value = false
            } else {
                _noSePudoLeer.value = true
            }
        }
        // Los folios van DESPUÉS de la bandeja: si la red se cayó entre las dos lecturas, la última palabra es la suya. «Cargando»
        // cubre las dos para que «No hay pedidos por ahora» no salga mientras los folios todavía no se sabe si existen.
        refrescarPorPagar(comoBandeja)
        _cargando.value = false
    }

    /** La lista «Rappi · por cobrar» con sus páginas extra. La falla de una lectura nunca borra lo último que se vio. */
    private suspend fun refrescarPorCobrar(forzar: Boolean = false) {
        if (!forzar && !muestraReparto) return
        val primera = try {
            leerPorCobrar(null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        primera.onSuccess { lista ->
            var actual = lista
            var pagina = 0
            while (pagina < paginasExtraPorCobrar && actual.nextCursor != null) {
                val siguiente = try {
                    leerPorCobrar(actual.nextCursor)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }.getOrNull() ?: break
                actual = actual.copy(
                    pedidos = (actual.pedidos + siguiente.pedidos).distinctBy { it.orderId },
                    truncated = siguiente.truncated,
                    nextCursor = siguiente.nextCursor,
                )
                pagina++
            }
            _porCobrar.value = actual
            if (!muestraTienda) _sinConexion.value = false
        }.onFailure {
            Log.d(TAG, "«Por cobrar» sin respuesta: ${it.message}")
            if (it is IOException) _sinConexion.value = true
        }
    }

    fun cargarMasPorCobrar() {
        if (_porCobrar.value?.nextCursor == null || _cargandoMas.value) return
        _cargandoMas.value = true
        viewModelScope.launch {
            try {
                paginasExtraPorCobrar++
                mutex.withLock { refrescarPorCobrar() }
            } finally {
                _cargandoMas.value = false
            }
        }
    }

    fun cargarMas() {
        if (!_hayMas.value || _cargandoMas.value) return
        _cargandoMas.value = true
        viewModelScope.launch {
            try {
                paginasExtra++
                refrescar()
            } finally {
                _cargandoMas.value = false
            }
        }
    }

    // MARK: - Acciones (sólo en línea, nunca encoladas)

    fun aceptar(orderId: String, minutos: Int) {
        // Aquí y no sólo en el botón: ningún camino de la vista (el botón, los minutos de un diálogo ya abierto) se la salta.
        if (orderId in confirmando || buscar(orderId)?.let(::sePuedeAceptar) == false) return
        ejecutar(
            orderId, muestraAccionesDePedido, sonidoCambia = true,
            // Después de releer: se imprime el pedido ACEPTADO que dijo el servidor (con su hora estimada), nunca la foto de
            // antes de aceptar. Si la relectura falló o el pedido no está, no se imprime de una foto vieja: el siguiente latido
            // lo hace por `needsPrint`.
            alHechoYReleido = { buscar(orderId)?.takeIf { it.status in IMPRIMIBLES }?.let { imprimir(it) } },
            pin = pinDeActualizar(AccionDeFolio.ACEPTAR, folioDe(orderId)),
        ) { token, sello ->
            // Permisos 4e-1: ANTES de aceptar, para que la comanda se reclame con el mismo PIN aunque se pierda la respuesta (el pedido
            // aparece ya «En preparación»). Sólo la usa mientras siga en la sesión la misma persona.
            if (token != null) persona()?.let { recordarAutorizacionDeComanda(orderId, it, token) }
            repositorio.accept(orderId, minutos, token, sello)
        }
    }

    /** Cuántas lecturas de la bandeja han salido: cada una toma su número ANTES de preguntar. */
    private var lecturasIniciadas = 0L

    /**
     * Pedidos a los que el servidor dijo «confirmando el pago» (409) -> la última lectura que ya había salido entonces. Siguen sin
     * poder aceptarse aunque la relectura falle; sólo una lectura posterior a ese número los suelta.
     */
    private val confirmando = mutableMapOf<String, Long>()

    private fun marcarConfirmando(orderId: String) {
        confirmando[orderId] = lecturasIniciadas
        val s = _secciones.value
        _secciones.value = s.copy(porAceptar = s.porAceptar.map { if (it.orderId == orderId) it.copy(cardStatus = "CONFIRMING") else it })
        // R2-6: si es un pagado en línea, también espera; antes el botón viejo volvía si la relectura fallaba.
        if (_porPagar.value?.tarjetasPorAbrir?.any { it.orderId == orderId } == true) {
            confirmandoFolio[orderId] = generacionDeFolios
            _cobrandoEnOtraCaja.value = confirmandoFolio.keys.toSet()
        }
    }

    /**
     * D661 (Task 11): «Abrir y cobrar» un pedido pagado con tarjeta en línea en «No, entran solos». Abrir ES cobrar (el SERVIDOR cobra la
     * tarjeta apartada y lo pasa a «Por entregar»), así que sale SÓLO de este toque: entrar a la pantalla, releer o «Cargar más» nunca abren
     * nada. Sólo un pedido que la lista de ahora trae por abrir, que otra caja no está cobrando y con `orders:update`. Sólo en línea: nunca
     * se encola. Pase lo que pase se relee: el SERVIDOR dice dónde quedó (otra caja lo abrió = ya está en «Por entregar»; se está cobrando =
     * «Cobrándose en otra caja…»; se liberó = «ya no está disponible»). La comanda NO sale de la respuesta: la saca el vigilante de una
     * lectura fresca (`comandasPorImprimir`), y el vigilante relee ya para que el sonido pare en esta lectura.
     */
    fun abrirYCobrar(orderId: String) {
        val tarjeta = _porPagar.value?.takeIf { it.disponible }?.tarjetasPorAbrir?.firstOrNull { it.orderId == orderId } ?: return
        if (tarjeta.cobrando || orderId in _cobrandoEnOtraCaja.value) return
        ejecutar(
            orderId, permisoActualizar(),
            textoExito = TextosPedidosEnLinea.abiertoEnPorEntregar(tarjeta.orderNumber),
            textoSinConexion = TextosPedidosEnLinea.ABRIR_SIN_CONEXION,
            // Menor 1 de la revisión del PR #308: el 409 STALE de la segunda caja dice dónde quedó el pedido.
            textoYaNoDisponible = { estado ->
                when (estado) {
                    OnlineOrderStatus.ACCEPTED, OnlineOrderStatus.READY -> TextosPedidosEnLinea.abiertoEnPorEntregar(tarjeta.orderNumber)
                    OnlineOrderStatus.COMPLETED -> TextosPedidosEnLinea.pedidoYaCerrado(tarjeta.orderNumber)
                    else -> TextosPedidosEnLinea.YA_NO_DISPONIBLE
                }
            },
            alResponder = sondearFoliosDelVigilante,
        ) { _, _ -> repositorio.abrirPagadoEnLinea(orderId) }
    }

    /** [motivo] es el código del servidor (`OUT_OF_ITEMS`, `CLOSED`, `TOO_BUSY`, `OTHER`). */
    fun rechazar(orderId: String, motivo: String) = ejecutar(
        orderId, muestraAccionesDePedido, sonidoCambia = true, pin = pinDeActualizar(AccionDeFolio.RECHAZAR, folioDe(orderId)),
    ) { token, sello -> repositorio.reject(orderId, motivo, null, token, sello) }

    // La huella se toma ANTES de mandar la acción (null si no es un folio: la Bandeja de siempre).
    fun marcarListo(orderId: String) = ejecutar(
        orderId, muestraAccionesDePedido, huella = huellaDe(_porPagar.value, orderId),
        pin = pinDeActualizar(AccionDeFolio.LISTO, folioDe(orderId)),
    ) { token, sello -> repositorio.ready(orderId, token, sello) }

    fun marcarEntregado(orderId: String) = ejecutar(
        orderId, muestraAccionesDePedido, huella = huellaDe(_porPagar.value, orderId),
        pin = pinDeActualizar(AccionDeFolio.ENTREGADO, folioDe(orderId)),
    ) { token, sello -> repositorio.delivered(orderId, token, sello) }

    fun cancelar(orderId: String) = ejecutar(
        orderId, muestraCancelar, huella = huellaDe(_porPagar.value, orderId),
        pin = PinDeAccion(
            AccionDeFolio.CANCELAR, PERMISO_CANCELAR, permisoCancelar, TextosPedidosEnLinea.motivoDeAccion(AccionDeFolio.CANCELAR, folioDe(orderId)),
        ),
    ) { token, sello -> repositorio.cancel(orderId, token, sello) }

    /** 15/30/60 o `null` = reanudar. Sin `online-orders:pause` sí llega al servidor: su 403 `overridable` pide el PIN del gerente. */
    fun pausar(minutos: Int?) = ejecutar(CLAVE_PAUSA, permitido = true, textoExito = minutos?.let { TextosPedidosEnLinea.pausadaPor(it) }
        ?: TextosPedidosEnLinea.PAUSA_REANUDADA) { _, _ -> repositorio.pause(minutos) }

    /** «Reimprimir» (sin reclamar, sin confirmar): vuelve a sacar la comanda en ESTE aparato. */
    fun reimprimir(orderId: String) {
        if (!permisoActualizar()) return
        val pedido = buscar(orderId) ?: return
        if (orderId in _ocupados.value) return
        _ocupados.value = _ocupados.value + orderId
        viewModelScope.launch {
            try {
                val resultado = try {
                    reimprimirPedido(pedido)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ResultadoImpresion.NoSalio
                }
                _aviso.value = when (resultado) {
                    ResultadoImpresion.Impresa -> TextosPedidosEnLinea.REIMPRESA
                    is ResultadoImpresion.Parcial -> TextosPedidosEnLinea.noSalioEn(pedido.orderNumber, resultado.faltan)
                    else -> TextosPedidosEnLinea.REIMPRESION_FALLO
                }
            } finally {
                _ocupados.value = _ocupados.value - orderId
            }
        }
    }

    private fun buscar(orderId: String): OnlineOrder? = with(_secciones.value) {
        (porAceptar + enPreparacion + listos + hoy).firstOrNull { it.orderId == orderId }
    }

    /**
     * Fuera de la lectura y de la acción (que no esperan al papel). El reclamo y la comanda corren en [ImpresionDePedidoEnLinea],
     * que no repite el mismo pedido a la vez y no depende de que esta pantalla siga viva.
     */
    private fun imprimir(pedido: OnlineOrder) {
        viewModelScope.launch {
            try {
                imprimirSiToca(pedido)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo intentar la comanda de ${pedido.orderNumber}: ${e.message}")
            }
        }
    }

    fun cerrarAviso() { _aviso.value = null }

    // MARK: - Cobrar (Task A5): el pedido sin mesa se cobra con el flujo de pago de siempre

    private val _cobroAbierto = MutableStateFlow<CobroDePedido?>(null)

    /** El cobro que la pantalla tiene abierto ahora (uno a la vez). null = ninguno. */
    val cobroAbierto: StateFlow<CobroDePedido?> = _cobroAbierto.asStateFlow()

    /**
     * «Cobrar»: decide si se abre el cobro y por cuánto. 🔴 DINERO.
     * 1. Un cobro a la vez en la pantalla, y un toque en vuelo de ese pedido no hace nada.
     * 2. Si ESTE aparato tiene un efectivo de ese pedido guardado sin subir (`EN_VUELO`, `PENDING` o `SYNCING`), no abre
     *    otro: sin red la bandeja conserva el saldo viejo y el segundo cobro llevaría otra llave (Codex plan r1 #2, r2 #1).
     *    El aviso dice quién lo sube: la cola sola («se sube al volver la conexión») o un gerente («Operaciones por revisar»).
     * 3. El saldo lo dice el SERVIDOR (`preBillBalance.remainingBalanceCents`): otro aparato pudo abonar o descontar. Sin red,
     *    el último `remaining` de la bandeja (contrato con Rappi 2b), salvo que este aparato ya haya subido un efectivo de ese
     *    pedido (la bandeja vieja no lo sabe): «Reintenta cuando vuelva la conexión». Nunca se recalcula desde los renglones.
     * 4. Saldo 0 ⇒ no abre: «Pagado», y se relee la bandeja.
     * Después de cobrar NO se llama `delivered`: lo decide el servidor ([cobroTerminado] sólo relee).
     */
    fun cobrar(pedido: OnlineOrder) = abrirCobro(
        orderId = pedido.orderId,
        orderNumber = pedido.orderNumber,
        saldoGuardado = saldoDeLaLista(pedido.remainingCents, completa = { !_hayMas.value }) {
            _secciones.value.let { it.porAceptar + it.enPreparacion + it.listos + it.hoy }
                .firstOrNull { it.orderId == pedido.orderId }?.remainingCents
        },
        plataforma = null,
        origenConSaldo = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_EN_LINEA,
        origenSinSaldo = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_EN_LINEA_SIN_SALDO_ACTUALIZADO,
        permitido = muestraTienda,
        productos = pedido.items,
    )

    /**
     * Tienda híbrida (A3): «Cobrar» de un folio de «Por pagar». Las MISMAS guardas que [cobrar] (un efectivo de este aparato sin
     * subir bloquea; con red el saldo del servidor, con abono lo que falta y nunca el total; sin red el último `remaining` de la
     * lista, sólo efectivo), más la relectura del folio con red: si su cuenta ya se canceló (venció o lo cancelaron) no abre el
     * cobro y dice «cóbralo como venta normal»; si otra caja ya lo cobró, lo dice con la hora. Abierto, el cobro lleva el texto
     * del folio vencido para el 400 de cuenta cancelada (decisión 16: ese efectivo en vivo se rechaza y su reserva se borra).
     */
    fun cobrarFolio(pedido: OnlineOrder) {
        // Codex r2: con un «Ya llegó» en camino el «Cobrar» de los folios espera (ese mismo folio puede estar naciendo).
        if (hayYaLlegoEnCurso(_ocupados.value)) return
        abrirFolio(pedido)
    }

    private fun abrirFolio(pedido: OnlineOrder, alTerminar: () -> Unit = {}) = abrirCobro(
        orderId = pedido.orderId,
        orderNumber = pedido.orderNumber,
        saldoGuardado = { pedido.remainingCents }, // no se usa: sin red, el folio cobra lo que dice la copia guardada (R104)
        plataforma = null,
        origenConSaldo = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_EN_LINEA,
        origenSinSaldo = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_EN_LINEA_SIN_SALDO_ACTUALIZADO,
        // R14: cobrar lo que ya existe nunca depende del plan; el folio sólo se ve si el servidor tiene la sección.
        permitido = true,
        productos = pedido.items,
        folio = pedido,
        alTerminar = alTerminar,
    )

    /**
     * Rappi 2b: «Cobrar» de un pedido de «Rappi · por cobrar». Las MISMAS guardas que [cobrar] (cola del aparato, saldo del
     * servidor, sin red el último saldo visto, 0 ⇒ «Pagado»); cobra sólo en efectivo y sin propina (lo decide el origen).
     */
    fun cobrarDeReparto(pedido: PedidoPorCobrar) = abrirCobro(
        orderId = pedido.orderId,
        orderNumber = pedido.orderNumber,
        saldoGuardado = saldoDeLaLista(
            pedido.remainingBalanceCents,
            completa = { _porCobrar.value?.let { it.disponible && it.nextCursor == null && !it.truncated } == true },
        ) { _porCobrar.value?.pedidos?.firstOrNull { it.orderId == pedido.orderId }?.remainingBalanceCents },
        plataforma = pedido.thirdPartyLabel,
        origenConSaldo = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_DE_PLATAFORMA_EFECTIVO,
        origenSinSaldo = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_DE_PLATAFORMA_EFECTIVO_SALDO_GUARDADO,
        permitido = muestraReparto,
    )

    /**
     * «Mi equipo» y reparto, sin red: lo último que dijo la lista del pedido, leído al USARSE y no al tocar (Codex r4 #1): durante la
     * consulta del saldo otra lectura pudo traer lo que falta tras un abono de otro aparato. Si estaba en la lista al tocar y la lista
     * COMPLETA más nueva ya no lo trae (otra caja lo saldó o se canceló, Codex r5 #1), null: no se cobra. Si no estaba al tocar o la
     * lista está incompleta, lo del toque, como antes.
     */
    private fun saldoDeLaLista(delToque: Long, completa: () -> Boolean, enLaLista: () -> Long?): () -> Long? {
        val estabaAlTocar = enLaLista() != null
        return { enLaLista() ?: delToque.takeUnless { estabaAlTocar && completa() } }
    }

    private fun abrirCobro(
        orderId: String,
        orderNumber: String,
        /** Sin red, el saldo de «Mi equipo» y reparto ([saldoDeLaLista]); null = ya no está en la lista. El folio usa su copia. */
        saldoGuardado: () -> Long?,
        plataforma: String?,
        origenConSaldo: com.avoqado.pos.payment.domain.OrigenDelCobro,
        origenSinSaldo: com.avoqado.pos.payment.domain.OrigenDelCobro,
        permitido: Boolean,
        productos: List<OnlineOrderItem> = emptyList(),
        /** A3: el folio de «Por pagar» que se cobra (null = pedido de «Mi equipo» o de reparto, como siempre). */
        folio: OnlineOrder? = null,
        /** «Ya llegó»: se llama UNA vez, cuando el cobro ya se abrió o dejó su aviso, o en cada salida temprana (su botón deja «Abriendo…»). */
        alTerminar: () -> Unit = {},
    ) {
        if (!permisoActualizar() || !permisoCobrar() || !permitido || _cobroAbierto.value != null || orderId in _ocupados.value) {
            alTerminar()
            return
        }
        // hz:23731050:D2: con la marca de «abriendo» (su «Cobrar» dice «Abriendo…»); se sueltan juntas en el `finally`.
        _ocupados.value = _ocupados.value + setOf(orderId, llaveDeAbriendo(orderId))
        viewModelScope.launch {
            try {
                // R100: UNA sola pregunta por todo el dinero de este aparato que el SERVIDOR todavía no confirma. El negocio se toma una vez:
                // la revisión de antes de abrir pregunta por el mismo.
                val venue = venueActual()
                // Codex r3 #1: una marca «aquí ya se cobró» que nace y se suelta durante la espera no deja rastro; se cuenta antes.
                val soltadasAlEmpezar = foliosConTarjeta.vecesSoltada(orderId)
                // 🔴 D13: la foto de la puerta del efectivo, ANTES de revisar y de leer el saldo: lo que el saldo ya cuenta es lo confirmado
                // hasta aquí. Todo lo que llegue después (en la espera, al leer la copia o con el cobro ya abierto) lo frena la puerta del
                // efectivo de la pantalla de cobro, donde se aparta. Si no se puede leer, la foto queda vacía: frena de más, nunca de menos.
                val conocido = try {
                    // Las marcas soltadas se fijan al abrir (abajo): antes, una soltada durante la espera ya la frena `vecesSoltada`.
                    com.avoqado.pos.payment.domain.DineroConocido.antesDeLeerElSaldo(cobrosEnEfectivo(orderId), soltadasHasta = 0L)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "No se pudo tomar la foto del dinero de $orderNumber: ${e.message}")
                    com.avoqado.pos.payment.domain.DineroConocido.NADA
                }
                val dinero = dineroSinConfirmar(venue, orderId, esFolio = folio != null)
                if (dinero.bloquea) {
                    _aviso.value = dinero.aviso
                    return@launch
                }
                val leido = try {
                    repositorio.saldoDelPedido(orderId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
                // Codex r6 #1: mientras se esperaba el saldo, otra entrada del POS (cerrar la bandeja → Pedidos → detalle → efectivo) pudo
                // guardar un efectivo de esta orden. Se revisa todo el dinero otra vez al terminar la espera y ANTES de elegir el saldo: de
                // elegirlo a abrir no puede haber espera (r3 #2).
                val dineroTrasEsperar = dineroSinConfirmar(venue, orderId, esFolio = folio != null)
                if (dineroTrasEsperar.bloquea) {
                    _aviso.value = dineroTrasEsperar.aviso
                    return@launch
                }
                val saldo = leido.map { it.saldoCents }.getOrElse { error ->
                    if (error is IOException) {
                        // Sin red es un estado normal: se cobra el último saldo que dijo la bandeja. Salvo que ESTE aparato ya
                        // haya subido un efectivo de ese pedido: la bandeja vieja no sabe de él y se cobraría dos veces
                        // (Ruling 21 #3). Se espera a la red, que trae el saldo del servidor.
                        val yaSubio = try {
                            efectivoYaSubido(orderId)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "No se pudo revisar lo subido de $orderNumber: ${e.message}")
                            true
                        }
                        if (yaSubio) {
                            _aviso.value = TextosPedidosEnLinea.REINTENTA
                            return@launch
                        }
                        if (folio == null) {
                            saldoGuardado() ?: run {
                                _aviso.value = TextosPedidosEnLinea.YA_NO_DISPONIBLE
                                return@launch
                            }
                        } else {
                            // W-1: UNA foto de la copia decide la tarjeta, las marcas y el saldo que se cobra (`alinearConLaCopia`).
                            val copia = alinearConLaCopia()
                            if (cobradoConSaldoAqui(orderId)) {
                                // A1: esta caja ya cobró con saldo este folio y la copia guardada todavía no lo cuenta: su saldo es de
                                // antes del cobro. Se espera a la red (la marca la suelta la copia que ya lo cuenta).
                                _aviso.value = TextosPedidosEnLinea.FOLIO_COBRADO_CON_SALDO
                                return@launch
                            }
                            // R104: el saldo de un folio sin red sale SÓLO de esa copia. Si no está ahí (p. ej. vino de una página
                            // extra), no se inventa ni se reusa uno. W-1 (Codex r1 #1): tampoco si la pantalla tiene una lectura MÁS NUEVA
                            // que el disco no aceptó: la copia es vieja y la tarjeta dice otra cosa; se espera a la red.
                            val memoria = _porPagar.value
                            val copiaVieja = copia != null && memoria != null && memoria.disponible && memoria.numero > copia.numero
                            val enLaCopia = if (copiaVieja) null else copia?.porPagar?.firstOrNull { it.orderId == orderId }
                            if (enLaCopia == null) {
                                _aviso.value = TextosPedidosEnLinea.FOLIO_SIN_SALDO_GUARDADO
                                return@launch
                            }
                            enLaCopia.remainingCents
                        }
                    } else {
                        // El servidor contestó otra cosa (404, 5xx, JSON roto): no se adivina con la bandeja.
                        Log.w(TAG, "Saldo de $orderNumber no leído: ${error.message}")
                        _aviso.value = TextosPedidosEnLinea.SALDO_NO_LEIDO
                        return@launch
                    }
                }
                // A3: con red se relee el folio. Su cuenta cancelada (venció o lo cancelaron) no se cobra: el SERVIDOR rechazaría el
                // efectivo en vivo (regla del founder del 3-oct). Saldada, ya la cobró otra caja. Las dos releen la lista.
                val releido = leido.getOrNull()
                if (folio != null && releido != null) {
                    val cerrada = releido.estadoDeLaCuenta in CUENTAS_CERRADAS
                    // Una cancelada «no debe» aunque nadie pagó: saldada sólo si está viva o si de verdad entró un cobro.
                    val pagada = releido.saldoCents <= 0L && (!cerrada || releido.pagadoA != null)
                    val aviso = when {
                        // Si el cobro salió de ESTE aparato (su fila ya subió), no se culpa a «otra caja».
                        pagada -> TextosPedidosEnLinea.folioYaPagado(
                            releido.pagadoA?.let(::horaDelNegocio), enEstaCaja = cobradoAqui(orderId), donde = dondeQuedo(folio),
                        )
                        cerrada -> textoDeFolioCerrado(folio.acceptDeadlineAt, java.time.Instant.ofEpochMilli(ahoraMs()))
                        else -> null
                    }
                    if (aviso != null) {
                        _aviso.value = aviso
                        refrescar(imprimirPendientes = false)
                        return@launch
                    }
                }
                if (saldo <= 0L) {
                    _aviso.value = TextosPedidosEnLinea.PAGADO
                    refrescar(imprimirPendientes = false)
                    return@launch
                }
                if (saldo > Int.MAX_VALUE) {
                    _aviso.value = TextosPedidosEnLinea.SALDO_NO_LEIDO
                    return@launch
                }
                // 🔴 P1 (Codex W-1 r6 #2): lo de arriba ESPERÓ (el saldo del servidor, la copia guardada) y mientras tanto la terminal pudo
                // confirmar el cobro con tarjeta de esta orden; con la consulta fallando sin red (o con el servidor sin contarlo aún) se abría
                // el efectivo de un folio ya pagado. Se vuelve a revisar la tarjeta justo antes de abrir, SIN NINGUNA ESPERA hasta abrir
                // (Codex r3 #2: una espera aquí deja viejo el saldo ya elegido; el efectivo de la cola se revisó al terminar la espera):
                // - un positivo, su marca o un saldo en duda frenan con su texto;
                // - lo que ya no deja rastro tampoco se fía (r2 #1 y r3 #1): si las tarjetas en duda de esta orden no son las del principio,
                //   o una marca suya se soltó mientras tanto (se confirmó, salió de la lista y una lectura nueva la soltó), no se abre.
                val dineroAlAbrir = dineroConTarjeta(venue, orderId, esFolio = folio != null)
                if (dineroAlAbrir.bloquea) {
                    _aviso.value = dineroAlAbrir.aviso
                    return@launch
                }
                if (dineroAlAbrir.tarjetasEnDuda != dinero.tarjetasEnDuda || foliosConTarjeta.vecesSoltada(orderId) != soltadasAlEmpezar) {
                    _aviso.value = TextosPedidosEnLinea.TARJETA_CAMBIO
                    return@launch
                }
                if (!permisoActualizar() || !permisoCobrar()) return@launch
                // Dos toques rápidos en pedidos distintos pasan los dos la revisión del principio: el que tarda más no
                // reemplaza a un cobro que ya está abierto (el cajero pudo haber recibido el efectivo del primero).
                if (_cobroAbierto.value != null) return@launch
                // (d) Una tarjeta en duda no frena el efectivo (founder, 2-nov «B»): sólo se avisa (la de AHORA).
                _aviso.value = dineroAlAbrir.aviso
                _cobroAbierto.value = CobroDePedido(orderId = orderId, orderNumber = orderNumber, saldoCents = saldo.toInt(),
                    origen = if (leido.isSuccess) origenConSaldo else origenSinSaldo, plataforma = plataforma,
                    renglones = leido.getOrNull()?.let { renglonesParaVer(productos, it.precios, it.saldoCents) }.orEmpty(),
                    esFolio = folio != null, venceA = folio?.acceptDeadlineAt,
                    cliente = leido.getOrNull()?.cliente,
                    // D13: lo soltado hasta este instante ya lo contaba quien lo soltó (la copia o el servidor); lo de después, no. Y los
                    // pagos que trajo la MISMA respuesta del saldo (con red): un efectivo subido que esté ahí ya lo cuenta el saldo.
                    dineroConocido = conocido.copy(soltadasHasta = FoliosCobradosConTarjeta.secuencia(), pagosContados = leido.getOrNull()?.pagos))
            } finally {
                _ocupados.value = _ocupados.value - setOf(orderId, llaveDeAbriendo(orderId))
                alTerminar()
            }
        }
    }

    /**
     * 🔴 R100 (como R89 en la TPV): TODO el dinero de [orderId] que ESTE aparato tiene y el SERVIDOR todavía no confirma. Lo consulta
     * cada «Cobrar» de la bandeja (folio, «Mi equipo» y reparto). En orden:
     * - (a) la cola de efectivo: en cola, o fallido / por revisar sin reconocer ⇒ bloquea con su texto de siempre;
     * - (b) un positivo de tarjeta que sigue en la lista durable (respuesta directa, desenlace tardío o conciliación) ⇒ bloquea;
     * - (c) la marca «aquí ya se cobró» que dejó ese positivo al salir de la lista ⇒ bloquea;
     * - (d) una tarjeta EN DUDA de la orden ⇒ NO bloquea (founder, 2-nov «B»): se cobra y se avisa;
     * - (e) A1: un cobro con SALDO mandado y sin confirmar ⇒ bloquea («Comprobando el cobro con saldo…»). Su marca, ya confirmado,
     *   sólo frena sin red (`cobradoConSaldoAqui` en [abrirCobro]): con red manda el saldo del servidor.
     * Si algo truena, falla CERRADO.
     */
    internal suspend fun dineroSinConfirmar(venueId: String?, orderId: String, esFolio: Boolean): DineroSinConfirmar = try {
        when (efectivoDelPedido(orderId)) {
            // Los dos de efectivo bloquean; el texto dice la verdad de quién lo sube (Ruling 21 #2).
            EfectivoDelPedido.EN_COLA -> DineroSinConfirmar(bloquea = true, aviso = TextosPedidosEnLinea.COBRO_EN_EFECTIVO_GUARDADO)
            EfectivoDelPedido.POR_REVISAR -> DineroSinConfirmar(bloquea = true, aviso = TextosPedidosEnLinea.COBRO_EN_EFECTIVO_POR_REVISAR)
            else -> dineroConTarjeta(venueId, orderId, esFolio)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "No se pudo revisar el dinero sin confirmar de $orderId: ${e.message}")
        DineroSinConfirmar(bloquea = true, aviso = TextosPedidosEnLinea.SALDO_NO_LEIDO)
    }

    /** R100 (b)–(e), lo de tarjeta y saldo: SIN ESPERAS (se lee en memoria y en `SecureStorage`), para revisar justo antes de abrir. */
    private fun dineroConTarjeta(venueId: String?, orderId: String, esFolio: Boolean): DineroSinConfirmar = try {
        val tarjetas = cobrosConTarjeta(venueId).filter { it.orderId == orderId }
        val yaConTarjeta = if (esFolio) TextosPedidosEnLinea.FOLIO_COBRADO_CON_TARJETA else TextosPedidosEnLinea.PEDIDO_COBRADO_CON_TARJETA
        when {
            // (e) A1, Codex r1 #1: un cobro con saldo de esta orden que el servidor todavía no confirma (respuesta perdida, app
            // reiniciada). No se abre otro cobro con un importe de antes: el resolutor lo confirma en segundos con red.
            saldoEnDuda(orderId) -> DineroSinConfirmar(bloquea = true, aviso = com.avoqado.pos.giftcards.domain.TextosDeTarjetas.COMPROBANDO_COBRO)
            tarjetas.any { it.cobrado } -> DineroSinConfirmar(bloquea = true, aviso = yaConTarjeta)
            // Una marca de saldo (A1) NO frena aquí: con red manda el saldo del servidor; sin red la revisa `abrirCobro` (Codex r1 #4).
            foliosConTarjeta.marcasDe(venueId).any { it.orderId == orderId && !it.conSaldo } -> DineroSinConfirmar(bloquea = true, aviso = yaConTarjeta)
            tarjetas.isNotEmpty() -> DineroSinConfirmar(bloquea = false, aviso = com.avoqado.pos.payment.domain.CardChargeDecision.UNDETERMINED_MESSAGE,
                tarjetasEnDuda = tarjetas.map { it.requestId }.toSet())
            else -> DineroSinConfirmar.NADA
        }
    } catch (e: Exception) {
        Log.w(TAG, "No se pudo revisar el cobro con tarjeta de $orderId: ${e.message}")
        DineroSinConfirmar(bloquea = true, aviso = TextosPedidosEnLinea.SALDO_NO_LEIDO)
    }

    /** A1: ¿hay una marca «aquí ya se cobró con saldo» de [orderId] que la copia guardada todavía no cuenta? En duda, sí (cerrado). */
    private fun cobradoConSaldoAqui(orderId: String): Boolean = try {
        foliosConTarjeta.marcasDe(venueActual()).any { it.orderId == orderId && it.conSaldo }
    } catch (e: Exception) {
        true
    }

    /** ¿ESTE aparato ya subió un cobro de [orderId]? En duda, no: se dice lo de siempre («otra caja»). */
    private suspend fun cobradoAqui(orderId: String): Boolean = try {
        efectivoYaSubido(orderId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    /**
     * hz:a5bfc2b4:D1: dónde está un folio ya pagado. Uno de salida que espera su hora no se entrega todavía: se lee por id y se dice a qué hora
     * sale. null = esa lectura falló: se dice que ya se pagó, sin decir dónde está.
     */
    private suspend fun dondeQuedo(folio: OnlineOrder): String? = try {
        if (!folio.esDeSalida) TextosPedidosEnLinea.YA_ESTA_EN_POR_ENTREGAR
        else repositorio.pedidoEnLinea(folio.orderId).getOrNull()?.let { leido ->
            leido.salida?.sale?.let { TextosPedidosEnLinea.saleSola(cuandoSale(it, horaDelServidor())) } ?: TextosPedidosEnLinea.YA_ESTA_EN_POR_ENTREGAR
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /**
     * El cobro se cerró (cobrado, encolado sin red o cancelado): se suelta y se relee la bandeja. 🔴 Nunca `delivered`: pagado
     * y «Listo» lo entrega el servidor en la siguiente lectura; pagado y en preparación, a su hora o con el botón «Entregado».
     * hz:a5bfc2b4:D1: el vigilante también relee ya: si la red se cae enseguida, su última lista ya lo trae pagado y avisa a su hora.
     */
    fun cobroTerminado() {
        if (_cobroAbierto.value == null) return
        _cobroAbierto.value = null
        sondearFoliosDelVigilante()
        viewModelScope.launch {
            // A3: lo cobrado sin red se mueve a «Por entregar» YA, sin esperar a que la bandeja conteste (o se rinda).
            releerCobradosEnElAparato()
            refrescar(imprimirPendientes = false)
        }
    }

    private fun ejecutar(
        clave: String,
        permitido: Boolean,
        textoExito: String? = null,
        sonidoCambia: Boolean = false,
        alHechoYReleido: () -> Unit = {},
        /** R100: la huella del folio tomada ANTES de la petición; con la acción confirmada se esconde hasta que el SERVIDOR cambie. */
        huella: HuellaDeFolio? = null,
        /** hz:a5bfc2b4:D1: en qué estado se le sigue viendo tras la acción ([HuellaDeFolio.quedo]); null = se esconde. */
        quedo: (AccionResultado) -> OnlineOrderStatus? = { null },
        /** El texto neutro de «sin red» de esta acción. */
        textoSinConexion: String = TextosPedidosEnLinea.REINTENTA,
        /** El texto de un pedido que ya está en otro estado (409 STALE), según dónde quedó. */
        textoYaNoDisponible: (OnlineOrderStatus) -> String = { TextosPedidosEnLinea.YA_NO_DISPONIBLE },
        /** Lo que corre en cuanto llega la respuesta, sea cual sea (D661: el vigilante relee «Por pagar»). */
        alResponder: () -> Unit = {},
        /** Permisos 4e-1 (hz:1c2e2347:D7): la acción que un gerente puede autorizar con su PIN; null = nunca lo pide (pausar, abrir). */
        pin: PinDeAccion? = null,
        /** Con el [token] del PIN (o null) y el [sello] de la sesión que lo pidió (sólo con token). */
        llamada: suspend (token: String?, sello: Long?) -> AccionResultado,
    ) {
        if (!permitido) return
        if (clave in _ocupados.value) return
        // La llave entra ANTES de esperar al gerente: un segundo toque no abre otro teclado.
        _ocupados.value = _ocupados.value + clave
        viewModelScope.launch {
            try {
                val sello = generacion()
                val llave = pin?.let { LlavesDeAutorizacion.deFolio(it.accion, clave) }
                val envio = if (pin == null || llave == null) Envio.SinPin else autorizar(llave, pin.permiso, pin.tienePermiso(), pin.contexto)
                if (envio == Envio.NoMandar) return@launch
                val token = envio.token
                val resultado = try {
                    llamada(token, sello.takeIf { token != null })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AccionResultado.Error(e.message ?: "No se pudo completar la acción")
                }
                // Permisos 4e-1: entró o salió alguien con la petición en camino: su respuesta no se pinta y sus PIN se tiran.
                if (token != null && generacion() != sello) {
                    olvidarPines()
                    refrescar(imprimirPendientes = false)
                    return@launch
                }
                // Permisos 4e-1: sin respuesta (sin red, 502/504) o «confirmando el pago», el PIN se queda para el siguiente toque de la
                // misma persona; cualquier otra respuesta es definitiva y lo olvida.
                if (llave != null && resultado != AccionResultado.SinConexion && resultado !is AccionResultado.ConfirmandoPago) {
                    pines.remove(llave)
                }
                // Cualquier acción puede recibirlo: rechazar también, si otro aparato ya está cobrando (Codex ANDROID r2).
                if (resultado is AccionResultado.ConfirmandoPago) marcarConfirmando(clave)
                // Hecha (o ya no aplica): la tarjeta de antes no vuelve con sus botones aunque la relectura falle.
                if (huella != null && (resultado is AccionResultado.Hecho || resultado is AccionResultado.YaNoDisponible)) {
                    _ocultos.value = _ocultos.value + (clave to huella.copy(quedo = quedo(resultado)))
                    // R101: en la MISMA copia que la lista guardada, para que un reinicio no devuelva el botón viejo.
                    try {
                        guardarOcultos(_ocultos.value)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "No se pudo guardar lo escondido de ${huella.seccion}: ${e.message}")
                    }
                }
                _aviso.value = when (resultado) {
                    AccionResultado.Hecho -> textoExito
                    is AccionResultado.YaNoDisponible -> textoYaNoDisponible(resultado.status)
                    AccionResultado.SinConexion -> textoSinConexion
                    is AccionResultado.ConfirmandoPago -> resultado.mensaje
                    is AccionResultado.Error -> resultado.mensaje
                    // Permisos 4e-1 (hz:1c2e2347:D7): el texto del SERVIDOR; el botón sigue para pedir el PIN otra vez.
                    is AccionResultado.PinNoSirve -> resultado.texto
                }
                alResponder()
                // Siempre se relee: el servidor es el que dice dónde quedó el pedido.
                // El pedido salió de «por aceptar» (o ya no estaba): el aviso global para en ESTA petición, no en el siguiente compás.
                if (resultado is AccionResultado.Hecho || resultado is AccionResultado.YaNoDisponible) {
                    // D662 parte 2: tras pausar o «Reanudar», el banner global también relee (puede quitar «se pausó sola» ya).
                    if (clave == CLAVE_PAUSA || sonidoCambia) sondearVigilante()
                }
                // Los pendientes de impresión los maneja cada acción por su cuenta (aceptar, abajo) o el siguiente latido.
                refrescar(imprimirPendientes = false)
                if (resultado is AccionResultado.Hecho) alHechoYReleido()
            } finally {
                _ocupados.value = _ocupados.value - clave
            }
        }
    }

    companion object {
        const val INTERVALO_MS = 10_000L
        // Permisos 4e-1 (hz:1c2e2347:D7): los nombres EXACTOS de `avoqado-server/src/lib/permissions.ts`.
        private const val PERMISO_ACTUALIZAR = "orders:update"
        private const val PERMISO_CANCELAR = "orders:cancel-unpaid"
        private const val PERMISO_COBRAR = "payments:create"
        val LISTA_NO_DISPONIBLE = ListaPorCobrar(emptyList(), 0, false, null, disponible = false)
        val LISTA_FOLIOS_NO_DISPONIBLE = ListaPorPagar(
            false, false, 600, com.avoqado.pos.onlineorders.domain.ConteosPorPagar(0, 0), emptyList(), emptyList(),
            com.avoqado.pos.onlineorders.domain.CursoresPorPagar(null, null),
        )
        /** Los nombres de sección que entiende `GET …/to-pay?section=`. */
        const val SECCION_POR_PAGAR = "toPay"
        const val SECCION_POR_ENTREGAR = "toDeliver"
        /** «Se prepara al llegar»: los guardados (sólo esta sección acepta `q`). */
        const val SECCION_AL_LLEGAR = "alLlegar"
        private val SECCIONES = listOf(SECCION_POR_PAGAR, SECCION_POR_ENTREGAR, SECCION_AL_LLEGAR)
        /** El SERVIDOR corta `q` en 60; la caja también, para no mandar de más. */
        private const val Q_MAXIMO = 60
        private const val ESPERA_BUSQUEDA_MS = 300L

        /** Avisos de un cobro que sólo dicen «intenta otra vez»: tras «Ya llegó» los reemplaza el de sin confirmar (dice cómo reintentar). */
        private val AVISOS_DE_REINTENTO = setOf(
            TextosPedidosEnLinea.SALDO_NO_LEIDO,
            TextosPedidosEnLinea.FOLIO_SIN_SALDO_GUARDADO,
            TextosPedidosEnLinea.REINTENTA,
            TextosPedidosEnLinea.TARJETA_CAMBIO,
        )
        const val CLAVE_PAUSA = "__pausa__"
        /** `Order.status` de una cuenta que ya no admite un cobro nuevo en vivo (A3). */
        private val CUENTAS_CERRADAS = setOf("CANCELLED", "DELETED")
        private val IMPRIMIBLES = setOf(OnlineOrderStatus.ACCEPTED, OnlineOrderStatus.READY)
        private val ABIERTOS = setOf(
            OnlineOrderStatus.PENDING_ACCEPTANCE, OnlineOrderStatus.ACCEPTED, OnlineOrderStatus.READY,
        )
    }
}

/**
 * R100: lo que contesta `dineroSinConfirmar`. [bloquea] = «Cobrar» no abre; si no, [aviso] (si hay) se dice y se cobra igual.
 * [tarjetasEnDuda] = las solicitudes con tarjeta de la orden que siguen en duda (no frenan, founder «B»).
 */
data class DineroSinConfirmar(val bloquea: Boolean, val aviso: String?, val tarjetasEnDuda: Set<String> = emptySet()) {
    companion object {
        val NADA = DineroSinConfirmar(bloquea = false, aviso = null)
    }
}

/**
 * Un «Cobrar» de la bandeja ya decidido: la orden ([orderId] = `Order.id`) y el saldo que se cobra, en centavos enteros.
 * [apertura] = UNA por cada «Cobrar» (`PaymentFlowScreen`): vive aquí, en el ViewModel, porque la superposición de «Más» no
 * sobrevive a que se recree la Activity; al volver a abrirla, el cobro sigue donde iba en vez de arrancar otro.
 */
data class CobroDePedido(
    val orderId: String,
    val orderNumber: String,
    val saldoCents: Int,
    val origen: com.avoqado.pos.payment.domain.OrigenDelCobro = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_EN_LINEA,
    /** Rappi 2b: «Rappi» en un pedido de plataforma (el renglón dice «Rappi #folio»); null en un pedido de la tienda web. */
    val plataforma: String? = null,
    val apertura: String = java.util.UUID.randomUUID().toString(),
    /** D4: los productos del pedido, sólo para «Ver productos»; vacío sin red, en Rappi o si no cuadran ([renglonesParaVer]). */
    val renglones: List<com.avoqado.pos.payment.data.model.PaymentItem> = emptyList(),
    /** A3: un folio de «Por pagar» (el renglón dice «Folio W7K3P» y el 400 de cuenta cancelada lleva su texto). */
    val esFolio: Boolean = false,
    /** A3: la hora en que vence el folio, para decir «venció» o «se canceló» cuando el SERVIDOR rechaza el efectivo. */
    val venceA: java.time.Instant? = null,
    /** hz:86fd7984:D2: la clienta ligada, de la misma lectura del saldo; null sin red o sin clienta. */
    val cliente: com.avoqado.pos.onlineorders.domain.ClienteDelFolio? = null,
    /** 🔴 D13: la foto de la puerta del efectivo, tomada antes de leer el saldo (`abrirCobro`). */
    val dineroConocido: com.avoqado.pos.payment.domain.DineroConocido = com.avoqado.pos.payment.domain.DineroConocido.NADA,
) {
    /**
     * Lo que dice el cobro si el SERVIDOR rechaza el efectivo en vivo porque la cuenta ya se canceló, calculado AL FALLAR ([ahora]):
     * pasada su hora, venció; antes, otra caja lo canceló. null = no es un folio (como siempre).
     */
    fun textoSiLaCuentaSeCancelo(ahora: java.time.Instant): String? = if (esFolio) textoDeFolioCerrado(venceA, ahora) else null
}

/**
 * D4 (28-oct): lo que enseña «Ver productos» al cobrar un pedido de la tienda web. Nombre, cantidad, extras y nota salen de la
 * bandeja (lo mismo que la comanda); el precio de cada producto, del detalle del servidor. Se empatan por nombre, cantidad,
 * nota y nombres de extras (los del detalle son de AHORA: si otra caja los cambió, no empatan), y sólo se enseñan si TODO cuadra:
 * mismos productos, ninguno dudoso (dos iguales con precio distinto), precio por pieza exacto y la suma igual al saldo al
 * centavo. Si no, vacío y queda «Pedido #folio»: la lista nunca dice algo distinto de lo que se cobra. PURA.
 */
fun renglonesParaVer(productos: List<OnlineOrderItem>, precios: List<PrecioDeRenglon>?, saldoCents: Long): List<PaymentItem> {
    if (precios.isNullOrEmpty() || productos.size != precios.size || precios.sumOf { it.totalCents } != saldoCents) return emptyList()
    val porProducto = precios.groupBy { listOf(it.name, it.quantity, it.note, it.modifierNames.sorted()) }
    if (porProducto.values.any { mismos -> mismos.map { it.totalCents }.distinct().size > 1 }) return emptyList()
    val llave = { p: OnlineOrderItem -> listOf(p.name, p.quantity, p.note, p.modifiers.map { it.name }.sorted()) }
    if (productos.groupingBy(llave).eachCount() != porProducto.mapValues { it.value.size }) return emptyList()
    return productos.map { p ->
        val total = porProducto.getValue(llave(p)).first().totalCents
        if (p.quantity <= 0 || total % p.quantity != 0L) return emptyList()
        PaymentItem(
            name = p.name,
            quantity = p.quantity,
            unitPrice = (total / p.quantity).toInt(),
            lineTotal = total.toInt(),
            modifiers = p.modifiers.map { if (it.quantity > 1) "${it.quantity} × ${it.name}" else it.name },
            note = p.note,
        )
    }
}

/**
 * El carrito que siembra el cobro: UN renglón de importe por el saldo, para recoger (molde: `TableOrderScreen`). El dinero
 * real vive en la orden del servidor; el renglón sólo dice cuánto. PURA: la pantalla la guarda en un `remember(cobro)` para
 * que el carrito sea estable (es llave del arranque del cobro: uno nuevo por recomposición reiniciaba el flujo).
 */
fun carritoDelCobro(cobro: CobroDePedido): CartState = CartState(
    items = listOf(
        CartItem(
            id = "pedido-en-linea-${cobro.orderId}",
            type = CartItemType.CustomAmount,
            name = cobro.plataforma?.let { TextosPedidosEnLinea.notaDeReparto(it, cobro.orderNumber) }
                ?: if (cobro.esFolio) TextosPedidosEnLinea.folio(cobro.orderNumber) else TextosPedidosEnLinea.pedidoNumero(cobro.orderNumber),
            unitPrice = cobro.saldoCents,
        ),
    ),
    orderType = "PICKUP",
    renglonesParaVer = cobro.renglones,
)
