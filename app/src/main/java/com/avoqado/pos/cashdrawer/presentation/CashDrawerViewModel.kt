package com.avoqado.pos.cashdrawer.presentation

import com.avoqado.pos.cashdrawer.data.PapelDeApertura
import com.avoqado.pos.cashdrawer.data.PedidoDelPapel
import com.avoqado.pos.cashdrawer.data.ahoraMs
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.delay
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.reservations.data.ToquesEnLaCaja
import com.avoqado.pos.cashdrawer.data.LlegoDespues
import com.avoqado.pos.cashdrawer.data.LoQueLlegoDespues
import com.avoqado.pos.cashdrawer.data.PaginasDeMas
import com.avoqado.pos.cashdrawer.data.ComprobanteDeRetiro
import com.avoqado.pos.cashdrawer.data.ComprobantesDeRetiroPorImprimir
import com.avoqado.pos.cashdrawer.data.ResultadoDelRetiro
import com.avoqado.pos.cashdrawer.data.VentasPorCategoria
import com.avoqado.pos.cashdrawer.data.RetiroTicketBuilder
import com.avoqado.pos.cashdrawer.data.llaveDelRetiro
import com.avoqado.pos.cashdrawer.data.nombreDeLaSesion
import com.avoqado.pos.cashdrawer.domain.AccesoAlRetiro
import com.avoqado.pos.cashdrawer.domain.EfectivoAntesDeAbrir
import com.avoqado.pos.cashdrawer.domain.accesoAlRetiro
import com.avoqado.pos.cashdrawer.data.CierreConFondo
import com.avoqado.pos.cashdrawer.data.CuentaDelCierre
import com.avoqado.pos.cashdrawer.data.PreferenciasDelCierre
import com.avoqado.pos.cashdrawer.domain.puedeRetirar
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.OverrideResult
import com.avoqado.pos.core.data.network.PermissionOverrideRepository
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.dactilar.DedoAPin
import com.avoqado.pos.dactilar.DelDedo
import com.avoqado.pos.dactilar.QuienEntro
import com.avoqado.pos.dactilar.huellaDelPin
import com.avoqado.pos.printing.data.model.TablaDeAcentos
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import java.time.format.DateTimeFormatter
import java.util.UUID
import com.avoqado.pos.cashdrawer.data.EstadoDeLaApertura
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventType
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.printing.data.ESCPOSPrinter
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.PrinterRole
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.avoqado.pos.core.domain.RoleManager
import javax.inject.Inject
import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder

private const val TAG = "💰 CashDrawerVM"

private const val LO_QUE_TARDA_UN_GIRO_MS = 10_000L

/** hz:ddb06eb6:D3: lo más que «Caja» dice «Cargando la caja…» mientras le pregunta al SERVIDOR. */
internal const val TOPE_PREGUNTANDO_POR_LA_CAJA_MS = 5_000L

/** El ViewModel pregunta al nacer, un instante antes de que exista la pantalla: esa pregunta es de su visita. */
internal const val MARGEN_AL_ENTRAR_MS = 250L

/** El corte en pantalla: el de la caja recién cerrada o el que se tocó en Historial. Se lee de UNA fuente ([CashDrawerViewModel.corte]). */
data class CorteALaVista(
    val sessionId: String,
    /** Cierre con fondo (D6): la cuenta que confirmó la hoja, sólo mientras sale el corte recién cerrado (nunca del historial). */
    val cuenta: CuentaDelCierre? = null,
    /** Si QUIEN CERRÓ podía sacar el retiro: se captura al cerrar, no se vuelve a preguntar por quien esté dentro ahora. */
    val puedeRetirar: Boolean = true,
)

/** Lo que ve el cajero cuando el servidor dice que la caja que contó ya la había cerrado otro aparato (hz:de3ca3e4:D1). */
internal const val MENSAJE_CAJA_YA_CERRADA = "Esta caja ya la había cerrado otro aparato. Tu conteo no se guardó."

/** Lo mismo cuando la cerró el cierre AUTOMÁTICO del servidor (409 con `cierreAutomatico`). */
internal const val MENSAJE_CAJA_SE_CERRO_SOLA = "Esta caja ya se había cerrado sola. Tu conteo no se guardó."

/** Codex llave r4 #4: la cola no guardó el cierre; la caja sigue abierta. */
internal const val MENSAJE_CIERRE_NO_GUARDADO = "No se pudo guardar el cierre. Intenta de nuevo."

private fun esAvisoDeCajaYaCerrada(mensaje: String?) = mensaje == MENSAJE_CAJA_YA_CERRADA || mensaje == MENSAJE_CAJA_SE_CERRO_SOLA

enum class CashDrawerSection(val label: String) {
    // D2 (un mismo nombre, 12-dic): el encabezado dice "Caja" y la pestaña "Caja actual"; «Turno» queda sólo
    // para la jornada de una persona (checador).
    CURRENT("Caja actual"),
    HISTORY("Historial"),
}

private const val CADA_CUANTO_SE_PONE_AL_DIA_MS = 30_000L

@HiltViewModel
class CashDrawerViewModel @Inject constructor(
    private val repository: CashDrawerRepository,
    private val printerService: PrinterService,
    private val roleManager: RoleManager,
    private val tpvSettingsRepository: TpvSettingsRepository,
    private val conectividad: ConnectivityMonitor,
    private val permissionOverrideRepository: PermissionOverrideRepository,
    private val comprobantes: ComprobantesDeRetiroPorImprimir,
    private val secureStorage: SecureStorage,
    /** hz:45c542ef:D1: el dedo en «Autorizar retiro». Default para las pruebas que lo construyen a mano. */
    private val dedoAPin: DedoAPin? = null,
    /** hz:0e9fdf20:D24. Default, como [dedoAPin]. */
    private val anticipos: ToquesEnLaCaja? = null,
    /** hz:308c6202:D1. Default, como [dedoAPin]. */
    private val papelDeApertura: PapelDeApertura? = null,
) : ViewModel() {

    // MARK: - El papel del monto inicial (hz:308c6202:D1)

    val imprimiendoApertura: StateFlow<Boolean> = papelDeApertura?.imprimiendo ?: MutableStateFlow(false)

    /** El botón de Caja ya lo mandó a la impresora: se celebra. Al abrir no se dice nada (sale el papel) y si no salió lo dice la franja. */
    private val _aperturaEnviada = MutableStateFlow(false)
    val aperturaEnviada: StateFlow<Boolean> = _aperturaEnviada.asStateFlow()

    fun imprimeAlAbrir(): Boolean = papelDeApertura?.prendido() ?: false

    fun imprimirApertura() {
        _currentSession.value?.let { caja -> papelDeApertura?.imprimir(caja) { _aperturaEnviada.value = true } }
    }

    fun quitarAperturaEnviada() {
        _aperturaEnviada.value = false
    }

    /**
     * Conteo CIEGO de verdad (P1 Codex 27-ago): esconder el esperado sólo en la hoja de cierre no
     * servía si la cabecera lo enseñaba todo el día. Toast lo resuelve por PERMISO ("Cash Drawers
     * (Blind)" vs "Full"); aquí se espeja el permiso PROPIO del server `cash-drawer:view-expected`
     * (MANAGER+ de fábrica). 🔴 No puede ser `shifts:close`: el alias con `tpv-shifts:close` se lo
     * regala a cajeros y meseros (Codex, 2ª auditoría). Quien no lo tiene cuenta a ciegas.
     */
    val puedeVerEsperado: Boolean
        get() = roleManager.hasVenuePermission(PERMISO_VER_ESPERADO, ROLES_VER_ESPERADO)

    /** M2: el aparato está en «Ninguna» (no lleva caja): la pantalla no ofrece «Abrir caja». */
    val aparatoEnNinguna: Boolean
        get() = runCatching { repository.aparatoEnNinguna() }.getOrDefault(false)

    // MARK: - State

    private val _currentSession = MutableStateFlow<CashDrawerSessionEntity?>(null)
    val currentSession: StateFlow<CashDrawerSessionEntity?> = _currentSession.asStateFlow()

    private val _events = MutableStateFlow<List<CashDrawerEventEntity>>(emptyList())
    val events: StateFlow<List<CashDrawerEventEntity>> = _events.asStateFlow()

    private val _expectedAmountCents = MutableStateFlow(0)
    val expectedAmountCents: StateFlow<Int> = _expectedAmountCents.asStateFlow()

    /** Ya se leyó lo guardado en el aparato: antes no se sabe si hay caja ni cuánto debe haber, y la pantalla no lo afirma. */
    private val _cajaLeida = MutableStateFlow(false)
    val cajaLeida: StateFlow<Boolean> = _cajaLeida.asStateFlow()

    /** hz:bac4f430:D9: mientras la caja nueva no queda guardada en el aparato, la pantalla dice «Abriendo caja…» y no se abre otra. */
    private val _abriendoCaja = MutableStateFlow(false)
    val abriendoCaja: StateFlow<Boolean> = _abriendoCaja.asStateFlow()

    private val _selectedSection = MutableStateFlow(CashDrawerSection.CURRENT)
    val selectedSection: StateFlow<CashDrawerSection> = _selectedSection.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    // Tender breakdown for the corte (card + cash + other), keyed nowhere —
    // refetched per report shown. Empty until loaded / on failure.
    /** `null` = no se pudo consultar el desglose; lista vacía = el corte no tuvo cobros. */
    /**
     * 🔴 Movimientos que el servidor RECHAZÓ de plano. Antes se descartaban con un `Log.w` y
     * nadie se enteraba: el cajero cerraba su caja creyendo que su retiro había llegado, y el
     * arqueo salía con un faltante que no se podía explicar. Un fallo silencioso en dinero es
     * peor que uno ruidoso.
     */
    private val _rechazadas = MutableStateFlow<List<CashDrawerRepository.OperacionRechazada>>(emptyList())
    val rechazadas: StateFlow<List<CashDrawerRepository.OperacionRechazada>> = _rechazadas.asStateFlow()

    /**
     * 🔴 Cajas que se ADOPTARON del servidor en vez de abrir la del cajero (hallazgo I1). El
     * servidor liga en vez de rebotar y **nunca pisa el fondo de lo que ya estaba**: sin este aviso,
     * quien contó $2,000 opera sobre una caja de $500 y se entera al cerrar, como un sobrante de
     * $1,500 sin explicación.
     */
    private val _cajasAdoptadas = MutableStateFlow<List<CashDrawerRepository.CajaAdoptada>>(emptyList())
    val cajasAdoptadas: StateFlow<List<CashDrawerRepository.CajaAdoptada>> = _cajasAdoptadas.asStateFlow()

    /**
     * 🔴 «Por sincronizar» (P2 #4). Una caja cuyo `OPEN` sigue en la cola se veía IDÉNTICA a una que el servidor ya conoce, y se
     * DICE. No afirma nada de la conexión (hz:8095744c:D10).
     */
    private val _estadoDeLaApertura = MutableStateFlow(EstadoDeLaApertura.CONFIRMADA)
    val estadoDeLaApertura: StateFlow<EstadoDeLaApertura> = _estadoDeLaApertura.asStateFlow()

    /**
     * hz:nube0000:na12fc7f: el desglose por método de pago de CADA corte, por su llave ([llaveDelCorte]). Antes era UN solo valor
     * para todos: el corte B a media carga enseñaba (e imprimía) el de A, y la impresión del parcial escribía encima de lo que
     * hubiera en pantalla. Ahora sólo la pantalla escribe aquí ([loadTenderBreakdown]), cada lectura sólo toca SU corte y, dentro de
     * un corte, sólo publica la que empezó al último. La impresión del parcial lee por su cuenta ([printPartialCorte]).
     */
    private val _desgloses = MutableStateFlow<Map<String, DesgloseDelCorte>>(emptyMap())
    val desgloses: StateFlow<Map<String, DesgloseDelCorte>> = _desgloses.asStateFlow()

    /** Cuántas lecturas se han empezado de cada corte: sólo la última publica (una vieja que llega tarde no pisa a una nueva). */
    private val lecturasDelDesglose = mutableMapOf<String, Int>()

    /**
     * D68 #13 (prueba final del 13-nov): el corte hecho sin red seguía diciendo «No se pudo consultar el desglose por método de
     * pago…» después de volver la red, hasta tocar «Reintentar». Con el desglose en «No se pudo consultar», al volver la red se pide
     * otra vez ([recargarDesgloseSiFalta]); si la red volvió con una lectura en vuelo que después falla, se pide otra vez al terminar.
     * Sólo lo consume la lectura más reciente de ese corte, al terminar (nunca otra lectura al empezar).
     */
    private val reintentosDelDesglose = mutableMapOf<String, Triple<Long, Long?, String?>>()

    /**
     * El desglose por método de pago del corte [corte] (su ventana: [fromMillis]–[toMillis]), para la PANTALLA. [toMillis] `null` =
     * parcial, «hasta ahora»: se calcula al EMPEZAR cada lectura y nunca se guarda (Codex r5 del 17-nov: un reintento o una
     * impresión lenta pedían hasta una hora vieja, ganaban por ser los últimos y decían «No hubo cobros» después de un cobro). Mientras consulta,
     * el corte dice «Consultando…»; si falla, «No se pudo consultar» (como siempre: nunca se queda con un dato de otra ventana).
     * [sesionId]: la caja del corte (plan v12 §6): el SERVIDOR contesta con la foto que firmó, no con lo que llegó después.
     */
    fun loadTenderBreakdown(corte: String, fromMillis: Long, toMillis: Long?, sesionId: String? = null) {
        val lectura = (lecturasDelDesglose[corte] ?: 0) + 1
        lecturasDelDesglose[corte] = lectura
        publicarDesglose(corte, DesgloseDelCorte(filas = null, consultando = true))
        val hasta = toMillis ?: System.currentTimeMillis()
        viewModelScope.launch {
            var filas: List<CashDrawerRepository.TenderRow>? = null
            try {
                filas = repository.getTenderBreakdown(fromMillis, hasta, sesionId)
            } finally {
                if (lecturasDelDesglose[corte] == lectura) {
                    publicarDesglose(corte, DesgloseDelCorte(filas))
                    val otra = reintentosDelDesglose.remove(corte)
                    if (filas == null && otra != null) loadTenderBreakdown(corte, otra.first, otra.second, otra.third)
                }
            }
        }
    }

    private fun publicarDesglose(corte: String, desglose: DesgloseDelCorte) {
        _desgloses.value = _desgloses.value + (corte to desglose)
    }

    /** D68 #13: al volver la red, si el corte [corte] está en «No se pudo consultar», se pide otra vez (o al terminar la que va en vuelo). */
    fun recargarDesgloseSiFalta(corte: String, fromMillis: Long, toMillis: Long?, sesionId: String? = null) {
        val actual = _desgloses.value[corte]
        if (actual?.filas != null) return
        if (actual?.consultando == true) {
            reintentosDelDesglose[corte] = Triple(fromMillis, toMillis, sesionId)
        } else {
            loadTenderBreakdown(corte, fromMillis, toMillis, sesionId)
        }
    }

    /** «Ventas por categoría» de cada corte (hz:310453f8:D3), por su llave como [desgloses]. Sólo la pantalla escribe aquí. */
    private val _categorias = MutableStateFlow<Map<String, VentasPorCategoria>>(emptyMap())
    val categorias: StateFlow<Map<String, VentasPorCategoria>> = _categorias.asStateFlow()

    /** Cuántas lecturas se han empezado de cada corte: sólo publica la última. */
    private val lecturasDeCategorias = mutableMapOf<String, Int>()

    /** La red volvió con una lectura en vuelo: si ésa falla, se pide otra vez al terminar (como [reintentosDelDesglose]). */
    private val categoriasPorRepetir = mutableSetOf<String>()

    fun loadCategorias(corte: String, sesionId: String) {
        val lectura = (lecturasDeCategorias[corte] ?: 0) + 1
        lecturasDeCategorias[corte] = lectura
        _categorias.value += corte to VentasPorCategoria.Consultando
        viewModelScope.launch {
            var ventas: VentasPorCategoria = VentasPorCategoria.NoDisponible
            try {
                ventas = repository.getCategoriasDelCorte(sesionId)
            } finally {
                if (lecturasDeCategorias[corte] == lectura) {
                    _categorias.value += corte to ventas
                    if (categoriasPorRepetir.remove(corte) && ventas == VentasPorCategoria.NoDisponible) loadCategorias(corte, sesionId)
                }
            }
        }
    }

    /** Al volver la red, si a este corte le faltan sus categorías. */
    fun recargarCategoriasSiFaltan(corte: String, sesionId: String) {
        when (_categorias.value[corte]) {
            is VentasPorCategoria.Lista, VentasPorCategoria.SinSoporte -> Unit
            null, VentasPorCategoria.Consultando -> categoriasPorRepetir += corte
            else -> loadCategorias(corte, sesionId)
        }
    }

    /** El corte PARCIAL sigue vendiendo: sus dos consultas se piden juntas, o «Ventas netas» y las categorías dirían horas distintas. */
    fun cargarParcial(caja: CashDrawerSessionEntity) {
        loadTenderBreakdown(llaveDelCorte(caja), caja.openedAt, null, caja.id)
        loadCategorias(llaveDelCorte(caja), caja.id)
    }

    /** Al volver la red: si al parcial le falló una de las dos, se piden las dos. */
    fun recargarParcialSiFalta(caja: CashDrawerSessionEntity) {
        val corte = llaveDelCorte(caja)
        val falloElDesglose = _desgloses.value[corte]?.let { it.filas == null && !it.consultando } == true
        if (falloElDesglose || _categorias.value[corte] == VentasPorCategoria.NoDisponible) return cargarParcial(caja)
        recargarDesgloseSiFalta(corte, caja.openedAt, null, caja.id)
        recargarCategoriasSiFaltan(corte, caja.id)
    }

    /**
     * Las categorías del papel. El corte cerrado imprime lo que ya se ve; si falta, y siempre en el parcial (que imprime lo de este
     * momento), se consultan con el mismo tope que los vales: el papel nunca espera por ellas más de eso.
     */
    private suspend fun categoriasParaElCorte(session: CashDrawerSessionEntity, isPartial: Boolean): VentasPorCategoria {
        val aLaVista = _categorias.value[llaveDelCorte(session)]
        if (aLaVista == VentasPorCategoria.SinSoporte || (aLaVista is VentasPorCategoria.Lista && !isPartial)) return aLaVista
        if (!conectividad.isConnected.value || !conectividad.isServerReachable.value) return VentasPorCategoria.NoDisponible
        // La sucursal de la CAJA del corte, no la activa: el usuario puede cambiarla mientras se espera.
        val sucursal = session.venueId.ifBlank { secureStorage.venueId.orEmpty() }
        return consultarConTope(viewModelScope, TOPE_VALES_DEL_CORTE_MS) { repository.getCategoriasDelCorte(session.id, sucursal) }
            ?: VentasPorCategoria.NoDisponible
    }

    /** D68 #13: con red y servidor; lo observa sólo la pantalla del corte (perezoso: las pruebas que no lo leen no lo arman). */
    val enLinea: StateFlow<Boolean> by lazy {
        kotlinx.coroutines.flow.combine(conectividad.isConnected, conectividad.isServerReachable) { red, servidor -> red && servidor }
            .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly,
                conectividad.isConnected.value && conectividad.isServerReachable.value)
    }

    // End of day ("Cierre del día") — day summary + blockers.
    private val _endOfDay = MutableStateFlow<com.avoqado.pos.cashdrawer.data.EndOfDaySummary?>(null)
    val endOfDay: StateFlow<com.avoqado.pos.cashdrawer.data.EndOfDaySummary?> = _endOfDay.asStateFlow()

    private val _isLoadingEndOfDay = MutableStateFlow(false)
    val isLoadingEndOfDay: StateFlow<Boolean> = _isLoadingEndOfDay.asStateFlow()

    /** Varias cajas (Task 17): sin red, la caja de ESTE aparato con lo que sabe Room. null = no hay (o hubo red). */
    private val _cierreLocal = MutableStateFlow<CierreLocal?>(null)
    val cierreLocal: StateFlow<CierreLocal?> = _cierreLocal.asStateFlow()

    fun loadEndOfDay() {
        viewModelScope.launch {
            _isLoadingEndOfDay.value = true
            val resumen = repository.getEndOfDay()
            _endOfDay.value = resumen
            _cierreLocal.value = if (resumen == null) runCatching { cierreLocalDeEsteAparato() }.getOrNull() else null
            _isLoadingEndOfDay.value = false
        }
    }

    /**
     * Sin red el «Cierre del día» no puede reunir a los demás aparatos; lo que sí sabe este aparato es su propia caja abierta (y en
     * «Ninguna», la que quedó abierta de antes). Conteo ciego: sin el permiso, el «debe haber» no se enseña.
     */
    private suspend fun cierreLocalDeEsteAparato(): CierreLocal? {
        val sesion = repository.getOpenSession()
            ?: (if (repository.aparatoEnNinguna()) repository.sesionQueQuedoAbierta() else null)
            ?: return null
        val nombre = repository.nombreDeLaCaja(sesion.cajaId)
            ?: if (sesion.cajaId.isNullOrBlank()) CierreDelDiaPorCaja.NOMBRE_DE_LA_PRINCIPAL else "Caja de este aparato"
        val debeHaber = if (puedeVerEsperado) repository.computeExpectedAmount(sesion.id, sesion.startingAmountCents) else null
        return CierreLocal(nombre, debeHaber)
    }

    // MARK: - Init

    // 🔴 Van ANTES del `init`: Kotlin inicializa en orden de declaración, y `alEntrar()` los usa
    // en el mismo instante (viewModelScope corre en Main.immediate).
    /**
     * ¿Lo que se ve de la caja ya lo confirmó el servidor? `false` = la última consulta no llegó
     * (sin red): la pantalla y el corte sólo conocen lo que registró ESTE aparato, y lo dicen.
     */
    private val _confirmadoConServidor = MutableStateFlow(true)
    val confirmadoConServidor: StateFlow<Boolean> = _confirmadoConServidor.asStateFlow()

    /**
     * El corte de una caja, de la ÚNICA fuente ([CashDrawerRepository.corte]; Codex llave r4 #3, #5 y #6): la hoja que se abre al
     * cerrar, el detalle desde Historial y el papel enseñan lo mismo. Vivo: si a media pantalla llega el 409, el 200 corto o el corte
     * oficial, cambia solo. «Por confirmar» lo decide esa fuente con lo de ESA caja, no la última consulta de la caja abierta
     * (Codex llave r5 #5: un `/current` caído antes de un cierre aceptado dejaba el corte oficial en «Sin conexión»).
     */
    fun corte(sessionId: String): Flow<CashDrawerRepository.CorteDeLaCaja?> = repository.corte(sessionId)

    /** Las tarjetas del historial, de la misma regla que [corte]. */
    fun historial(): Flow<List<CashDrawerRepository.CajaCerrada>> = repository.historial()

    /** Dos entradas seguidas no mandan dos syncs encimados: el segundo espera al primero. */
    private val candadoDelSync = Mutex()

    /** El retiro en pantalla: hoja, teclado del gerente o aviso. Ver [tocarRetiro]. */
    private val _retiro = MutableStateFlow<RetiroUi>(RetiroUi.Cerrado)
    val retiro: StateFlow<RetiroUi> = _retiro.asStateFlow()

    /** Lo que quedó del retiro ya registrado: sin confirmar con el servidor, o sin papel. Tono normal, no de error. */
    private val _avisoDelRetiro = MutableStateFlow<String?>(null)
    val avisoDelRetiro: StateFlow<String?> = _avisoDelRetiro.asStateFlow()

    /**
     * Un papel por retiro: la reimpresión al entrar ([reimprimirPendientes]) y la del retiro recién hecho van por el mismo
     * candado, y la primera se salta los retiros que esta pantalla está registrando. Entrar dos veces seguidas (el `init` y la
     * pantalla) no saca dos copias. ponytail: por ViewModel; si se recrea a media impresión sale, a lo más, una copia
     * marcada REIMPRESIÓN (lo que ya acepta el ruling r3 #10).
     */
    private val candadoDelPapel = Mutex()
    private val retirosEnCurso = mutableSetOf<String>()

    /// Drawer-op failures were Log.e-only — the VM had NO error channel at
    /// all, so a failed pay-out/close looked identical to success. Va antes del `init`: [alEntrar] ya puede escribir aquí (el aviso de una caja
    /// que cerró otro aparato), y un campo declarado después se reiniciaría a `null` encima.
    val errorMessage = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    /** La caja cuyo «Tu conteo no se guardó» está en [errorMessage]; se marca vista sólo al cerrarlo ([cerrarAviso]). */
    private var avisoDeCajaEnPantalla: String? = null

    private fun mostrarAvisoDeCajaYaCerrada(sessionId: String) {
        avisoDeCajaEnPantalla = sessionId
        errorMessage.value = if (runCatching { repository.seCerroSola(sessionId) }.getOrDefault(false)) MENSAJE_CAJA_SE_CERRO_SOLA else MENSAJE_CAJA_YA_CERRADA
    }

    private fun mostrarElSiguienteAvisoDeCajaYaCerrada() {
        if (avisoDeCajaEnPantalla != null && esAvisoDeCajaYaCerrada(errorMessage.value)) return
        runCatching { repository.avisosDeCajaYaCerradaSinVer() }.getOrNull()?.firstOrNull()?.let(::mostrarAvisoDeCajaYaCerrada)
    }

    /**
     * El cajero cerró el aviso de Caja («Entendido» o fuera del diálogo). Si era el de una caja que cerró otro aparato, ESA caja
     * queda vista (las demás no) y sale la siguiente pendiente. Si otro error lo había tapado, no se vio: sigue pendiente.
     */
    fun cerrarAviso() {
        val vista = avisoDeCajaEnPantalla?.takeIf { esAvisoDeCajaYaCerrada(errorMessage.value) }
        avisoDeCajaEnPantalla = null
        errorMessage.value = null
        if (vista != null) {
            runCatching { repository.marcarAvisoVisto(vista) }
            mostrarElSiguienteAvisoDeCajaYaCerrada()
        }
    }

    /** De una en una (Codex r1 #5): la última en empezar es la última en pintar, y una lectura vieja no tapa a la nueva. Antes del `init`, que ya relee. */
    private val candadoDeLaRelectura = Mutex()

    /** Lo que se le preguntó al SERVIDOR en la última entrada; termina aunque no conteste. Antes del `init`, que ya pregunta. */
    private var consultaAlEntrar: Job? = null

    init {
        alEntrar()
    }

    /**
     * Codex llave r3 #5: cambia con cada cambio del cajón, también cuando nace una marca de «Tu conteo no se guardó». La pantalla lo
     * observa y llama [alCambiarLasMarcas]: el aviso sale aunque la cajera siga en el corte de esa caja. No se colecciona en
     * `viewModelScope`: un colector eterno ahí no termina nunca.
     */
    val cambiosDelCajon: StateFlow<Int> get() = repository.cambiosDelCajon

    fun alCambiarLasMarcas() {
        mostrarElSiguienteAvisoDeCajaYaCerrada()
        // hz:ddb06eb6:D3: la caja que otro abrió se ve en cuanto queda guardada, sin esperar al historial: también si contestó tarde o
        // si lo preguntó otra ventana de la app.
        if (_currentSession.value == null && !_abriendoCaja.value) viewModelScope.launch { releerSinTronar() }
        // Codex D9 r3 #2: «ya estaba abierta» se guarda justo después de la caja; si la pantalla releyó en medio, llega aquí.
        runCatching { repository.cajasAdoptadas() }.onSuccess { _cajasAdoptadas.value = it }
        // hz:133bb4b6:D3: el rechazo que la cola marca con Caja abierta sale ya en «Un movimiento no se registró», sin salir y volver.
        val habiaRechazadas = _rechazadas.value.isNotEmpty()
        runCatching { repository.operacionesRechazadas() }.onSuccess { _rechazadas.value = it }
        // hz:da5edf63:D1: y lo rechazado deja de contar en esta misma pantalla (o vuelve a contar, si el SERVIDOR sí lo tenía). Sólo lee
        // lo guardado (sin red).
        if (habiaRechazadas || _rechazadas.value.isNotEmpty()) viewModelScope.launch { releerSinTronar() }
        // hz:bac4f430:D9: el aviso de la apertura pendiente se quedaba puesto después de sincronizar. Sólo lee lo guardado (sin red).
        if (_estadoDeLaApertura.value != EstadoDeLaApertura.PENDIENTE) return
        viewModelScope.launch {
            val caja = _currentSession.value?.id
            if (runCatching { repository.estadoDeApertura(caja) }.getOrNull() != EstadoDeLaApertura.PENDIENTE) {
                releerSinTronar()
            }
        }
    }

    /** Sólo lo guardado en el aparato, sin red. */
    suspend fun releerSinTronar() {
        runCatching { releerLaCaja() }.onFailure { Log.e(TAG, "❌ Error releyendo la caja: ${it.message}") }
    }

    // La respuesta se anota DENTRO del candado: quien espera ese candado ([sincronizarOUsarLaQueVa]) la lee ya escrita.
    private suspend fun sincronizar(alDia: Boolean = false): Boolean =
        candadoDelSync.withLock { repository.syncFromApi(alDia).also { _confirmadoConServidor.value = it } }

    /**
     * 🔴 D7 (Codex r3 #1 y r4 #1, #2): entrar a Caja, abrir «Corte parcial» y tocar «Imprimir corte» le preguntan al SERVIDOR.
     * Si ya va una pregunta en camino se espera ESA: si el SERVIDOR no contestó, se usa su «no se supo» y no se forma otra
     * detrás (con el SERVIDOR colgado eran dos o tres topes seguidos antes del desglose); si contestó, se pregunta otra vez,
     * para que el papel traiga lo que entró mientras tanto (un retiro hecho en otro POS).
     */
    private suspend fun sincronizarOUsarLaQueVa(): Boolean {
        if (!candadoDelSync.isLocked) return sincronizar()
        val contesto = candadoDelSync.withLock { _confirmadoConServidor.value }
        return if (contesto) sincronizar() else false
    }

    /**
     * 🔴 CADA ENTRADA A CAJA PREGUNTA AL SERVIDOR, no sólo la primera.
     *
     * El ViewModel sobrevive entre visitas (días, en la D3), y volver a entrar sólo leía Room. Lo
     * que escribe el SERVIDOR —el egreso de un reembolso, la venta en efectivo cobrada en la
     * terminal u otro aparato, el cierre hecho en otro lado— no llegaba nunca: Testarudo,
     * 28-sep-2026, «Faltante $145» en la tablet contra $0.00 en el servidor, y Better Stack sin un
     * solo `GET /cash-drawer/current` en dos días. Espejo de iOS (`CashDrawerView.onAppear →
     * loadCurrentDrawer`): primero lo local (instantáneo, y lo único que hay sin red), luego el
     * servidor y se vuelve a pintar.
     */
    fun alEntrar() {
        // El aviso de un retiro es de la visita en que se hizo: este ViewModel vive días, y volver a Caja horas después con el
        // mismo «El retiro quedó registrado…» hacía creer que se había registrado otro (hz:45c542ef:D5).
        _avisoDelRetiro.value = null
        loadCurrentSession()
        viewModelScope.launch { reimprimirPendientes() }
        consultaAlEntrar = viewModelScope.launch {
            sincronizarOUsarLaQueVa()
            // Un cierre hecho sin red que, al volver la red, el servidor dijo que ya lo había firmado otro aparato. Se enseña y queda
            // pendiente hasta que el cajero toque «Entendido» ([cerrarAviso]): si Caja no estaba en pantalla, sale la próxima vez.
            mostrarElSiguienteAvisoDeCajaYaCerrada()
            loadCurrentSession()
        }
    }

    /** Sin red, con el SERVIDOR caído o en «Ninguna» no se espera a nadie: vale lo guardado. */
    fun hayAQuienPreguntarPorLaCaja(): Boolean = conectividad.isOnline() && !aparatoEnNinguna

    /**
     * 🔴 SÓLO PARA PRUEBAS (hz:29f1cd57:D1): dónde corre [esperarSiHayCaja]. El reloj de las pruebas de Compose sigue en el hilo que lo
     * despierta: si es uno de `Default`, a veces dibuja ahí mientras la prueba lee la pantalla, y truena. En la app no pasa: la
     * pantalla siempre regresa a su hilo.
     */
    internal var dondeEspera: CoroutineContext = Dispatchers.Default

    /**
     * hz:ddb06eb6:D3: la espera de UNA visita a «Caja», que entró a las [entroA] ([ahoraMs]). Regresa cuando ya se puede decir «No hay
     * caja abierta»: el SERVIDOR contestó algo que se le preguntó desde entonces, ya nadie está preguntando, se fue la red o pasaron
     * 5 s. Vive en la pantalla y aquí no guarda nada: este ViewModel lo comparten «Cierre del día» y todas las visitas, y ésas no pueden
     * terminarla.
     */
    suspend fun esperarSiHayCaja(entroA: Long) {
        // Con el reloj de verdad, no el de la pantalla: aunque ésta se atore, nadie se queda sin poder abrir.
        withContext(dondeEspera) {
            withTimeoutOrNull(entroA + TOPE_PREGUNTANDO_POR_LA_CAJA_MS - ahoraMs()) {
                val yaNoHayQueEsperar = merge(
                    repository.respuestaDeLaCaja.filterNotNull()
                        .filter { repository.esDeEstaCaja(it) && it.preguntadaA >= entroA - MARGEN_AL_ENTRAR_MS }.map { },
                    flow { consultaAlEntrar?.join(); emit(Unit) }, // no contestó, o ya nadie está preguntando
                )
                merge(
                    // Antes de decir que no hay se relee: la caja que llegó ya está guardada. Si a media lectura se va la red, no se espera.
                    yaNoHayQueEsperar.take(1).map { releerSinTronar() },
                    conectividad.isConnected.filter { !it }.map { },
                ).first()
            }
        }
    }

    /** Cuántas hojas y cortes hay abiertos. Con uno a la vista la caja no cambia debajo de quien captura o lee. */
    private var pausas = 0

    fun pausarAlDia() { pausas++ }

    fun seguirDespuesDeLaPausa() { pausas-- }


    /** Cambia cuando muere el proceso: una captura restaurada de OTRO ViewModel no sabe de qué caja era. */
    val instancia: String = java.util.UUID.randomUUID().toString()

    /**
     * hz:fb02e3e1:D1: con «Caja» a la vista, lo que cobra otro aparato no se veía hasta salir y entrar. Pregunta cada 30 s y al
     * volver la conexión. No pregunta mientras hay algo abierto, un aviso sin leer o algo por subir: preguntar reenvía la cola
     * ([CashDrawerRepository.syncFromApi]) y un retiro se quedaría esperando detrás.
     */
    suspend fun seguirAlDia() {
        var volvioLaRed = false
        // hz:054be7fb:D1: la primera vuelta de cada visita y la de volver la red bajan el historial entero; las demás, sólo la última caja
        // cerrada. Empieza en `true` porque esto arranca de cero al volver a la pantalla (WINDOWS minimizada, tableta bloqueada), y ahí
        // nadie más pregunta: la red pudo irse y volver sin que se viera.
        var historialEntero = true
        combine(conectividad.isConnected, conectividad.isServerReachable) { red, servidor -> red && servidor }
            .distinctUntilChanged()
            .collectLatest { enLinea ->
                if (!enLinea) {
                    volvioLaRed = true
                    return@collectLatest
                }
                while (true) {
                    if (volvioLaRed) historialEntero = true else delay(CADA_CUANTO_SE_PONE_AL_DIA_MS)
                    volvioLaRed = false
                    if (!puedePonerseAlDia()) continue
                    val alDia = !historialEntero
                    historialEntero = false
                    // En viewModelScope: salir de la pantalla corta la espera, nunca la lectura a medias.
                    viewModelScope.launch {
                        sincronizar(alDia)
                        releerSinTronar()
                    }.join()
                }
            }
    }

    /**
     * Con otra lectura en camino se salta la vuelta: quien espera turno arrancaría con lo que se haya abierto mientras tanto.
     * [alVolver] en otra visita y sin saber de ninguna caja, esa lectura es de antes: se pregunta igual (hz:ddb06eb6:D3).
     */
    fun puedePonerseAlDia(alVolver: Boolean = false): Boolean = pausas == 0 && errorMessage.value == null &&
        (!candadoDelSync.isLocked || (alVolver && _currentSession.value == null)) &&
        _avisoDelRetiro.value == null && _retiro.value == RetiroUi.Cerrado && !_cerrandoCaja.value &&
        printCorteResult.value == null && repository.movimientosPorSubir.value == 0 && roleManager.puedeOperarCajon &&
        conectividad.isConnected.value && conectividad.isServerReachable.value

    // MARK: - Navigation

    fun selectSection(section: CashDrawerSection) {
        _selectedSection.value = section
        when (section) {
            CashDrawerSection.CURRENT -> loadCurrentSession()
            CashDrawerSection.HISTORY -> loadHistory()
        }
    }

    /**
     * El cajero ya vio el aviso y decidió qué hacer con ese dinero: se saca de la cola.
     *
     * 🔴 Sobre una APERTURA no aplica y el repositorio la conserva (hallazgo I4): ahí el único
     * camino es [reintentarApertura], y por eso el aviso de una apertura no ofrece «Ya lo vi».
     */
    fun descartarRechazada(op: CashDrawerRepository.OperacionRechazada) {
        viewModelScope.launch {
            runCatching { repository.descartarRechazada(op.localKey) }
            releerSinTronar() // también relee los avisos
        }
    }

    /** Vuelve a intentar una APERTURA rechazada: se le quita la marca y se reproduce la cola. */
    fun reintentarApertura(op: CashDrawerRepository.OperacionRechazada) {
        viewModelScope.launch {
            runCatching { repository.reintentarApertura(op.localKey) }
            runCatching { repository.reproducirPendientes() }
            _rechazadas.value = runCatching { repository.operacionesRechazadas() }.getOrDefault(emptyList())
            loadCurrentSession()
        }
    }

    /** El cajero cerró el aviso de la caja adoptada. Sólo desaparece cuando él lo cierra. */
    fun descartarAvisoDeAdopcion(caja: CashDrawerRepository.CajaAdoptada) {
        viewModelScope.launch {
            runCatching { repository.descartarAvisoDeAdopcion(caja.sessionId) }
            _cajasAdoptadas.value = runCatching { repository.cajasAdoptadas() }.getOrDefault(emptyList())
        }
    }

    // MARK: - Load Data

    fun loadCurrentSession() {
        viewModelScope.launch {
            _isLoading.value = true
            try {
                // Primero lo guardado: con el servidor colgado, la cola de abajo tarda en contestar y Caja decía «No hay caja abierta»
                // con la caja abierta (hz:b258abec:D3, Codex r8 #3). Con la entrada que un cierre de la app dejó a medias, ya repuesta (r9 #4).
                runCatching { repository.reponerEntradasEncoladas() }
                releerLaCaja()
                // Un cierre que se quedó sin red se reintenta cada vez que se entra a Caja, no sólo al
                // crear el ViewModel (que sobrevive entre visitas): visto en la Samsung, 27-ago.
                runCatching { repository.reproducirCierresPendientes() }
                releerLaCaja()
            } catch (e: Exception) {
                Log.e(TAG, "❌ Error loading session: ${e.message}")
            } finally {
                _isLoading.value = false
            }
        }
    }

    /**
     * La caja, sus avisos y su estado, tal como están guardados en el aparato. No toca la red.
     */
    private suspend fun releerLaCaja() = candadoDeLaRelectura.withLock {
        // Codex D9 r1 #5: si la cola confirma a media lectura, la caja cambia de id; se lee una vez más para no quedarse con la
        // provisional.
        for (intento in 1..2) {
            val session = cajaGuardada()
            _rechazadas.value = runCatching { repository.operacionesRechazadas() }.getOrDefault(emptyList())
            _cajasAdoptadas.value = runCatching { repository.cajasAdoptadas() }.getOrDefault(emptyList())
            pintarLaCaja(session)
            _estadoDeLaApertura.value = runCatching { repository.estadoDeApertura(session?.id) }.getOrDefault(EstadoDeLaApertura.CONFIRMADA)
            if (cajaGuardada()?.id == session?.id) break
        }
    }

    // Varias cajas (Task 17): en «Ninguna», la caja que quedó abierta de antes, para poder cerrarla.
    private suspend fun cajaGuardada(): CashDrawerSessionEntity? = repository.getOpenSession()
        ?: if (repository.aparatoEnNinguna()) runCatching { repository.sesionQueQuedoAbierta() }.getOrNull() else null

    /**
     * hz:14c40593:D16: primero se lee todo y luego se publica junto. Publicando la caja antes que sus movimientos y su esperado, con
     * miles de ventas la pantalla decía «Efectivo esperado $0.00» y el retiro se comparaba contra ese cero.
     * Si la caja apareció después (se abrió desde un cobro), mientras se lee se dice «Cargando…» y no «No hay caja abierta».
     */
    private suspend fun pintarLaCaja(session: CashDrawerSessionEntity?) {
        if (session != null && _currentSession.value == null && !_abriendoCaja.value) _cajaLeida.value = false
        val eventos = session?.let { repository.getEvents(it.id) }.orEmpty()
        val esperado = session?.let { repository.computeExpectedAmount(it.id, it.startingAmountCents) } ?: 0
        _currentSession.value = session
        _events.value = eventos
        _expectedAmountCents.value = esperado
        _cajaLeida.value = true
    }

    private fun loadHistory() {
        viewModelScope.launch {
            _isLoading.value = true
            // La lista la pinta [historial] (se actualiza sola con lo que escriba la sincronización).
            try {
                sincronizar()
            } catch (e: Exception) {
                Log.e(TAG, "❌ Error loading history: ${e.message}")
            } finally {
                _isLoading.value = false
            }
        }
    }

    // MARK: - Actions

    /** Lo ya cobrado en efectivo con la caja cerrada, para «Abrir caja» (hz:nube0000:nadb8e1e). null = sin respuesta del SERVIDOR. */
    suspend fun efectivoAntesDeAbrir(): EfectivoAntesDeAbrir? = repository.efectivoAntesDeAbrir(guardarFoto = false)

    fun openSession(startingAmountCents: Int, papel: PedidoDelPapel) {
        if (!_abriendoCaja.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            var guardada = false
            try {
                repository.openSession(startingAmountCents) {
                    // La caja ya está en el aparato: se pinta sin esperar al servidor, «Por sincronizar» hasta que confirme.
                    guardada = true
                    papelDeApertura?.alAbrir(it, papel)
                    pintarLaCaja(it)
                    _estadoDeLaApertura.value = repository.estadoDeApertura(it.id)
                    _abriendoCaja.value = false
                }
                Log.d(TAG, "✅ Session opened")
            } catch (e: com.avoqado.pos.cashdrawer.data.AperturaNoGuardada) {
                Log.e(TAG, "❌ La apertura no quedó guardada en el aparato: ${e.message}")
                errorMessage.value = e.message
            } catch (e: com.avoqado.pos.cashdrawer.data.AperturaEnNinguna) {
                errorMessage.value = e.message
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "❌ Error opening session: ${e.message}")
                // Ya guardada, sigue en la cola: decir «No se pudo abrir» invitaba a abrir otra.
                if (!guardada) errorMessage.value = "No se pudo abrir la caja. Intenta de nuevo."
            } finally {
                _abriendoCaja.value = false
            }
            // 🔴 SE VUELVE A LEER LO GUARDADO, no se pinta lo que devolvió la apertura: mientras subía, el servidor pudo LIGARLA a
            // la caja de otro (hallazgos N1 y N4: aviso y fondo de ESA caja), renombrarla, rechazarla, o la cajera pudo cerrarla.
            // Va fuera del `try`: si la apertura falló, los avisos anteriores siguen siendo lo que hay que enseñar.
            runCatching { releerLaCaja() }.onFailure { Log.e(TAG, "❌ Error releyendo la caja: ${it.message}") }
        }
    }

    fun addPayIn(amountCents: Int, note: String?) {
        viewModelScope.launch {
            try {
                repository.addPayIn(amountCents, note) {
                    // hz:b258abec:D3: ya está en el aparato: se pinta sin esperar al servidor. Ya guardada, un tropiezo al pintar no la detiene.
                    runCatching { releerLaCaja() }.onFailure { Log.e(TAG, "❌ Error releyendo la caja: ${it.message}") }
                }
                loadCurrentSession()
                Log.d(TAG, "✅ Pay-in added: $amountCents")
            } catch (e: com.avoqado.pos.cashdrawer.data.EntradaNoRegistrada) {
                Log.e(TAG, "❌ ${e.message}")
                errorMessage.value = e.message
                loadCurrentSession()
            } catch (e: Exception) {
                Log.e(TAG, "❌ Error adding pay-in: ${e.message}")
                errorMessage.value = "No se pudo registrar la entrada de efectivo."
            }
        }
    }

    // MARK: - Retiro de efectivo (con o sin el PIN de un gerente)

    /**
     * Retiro con gerente (Task 11): quien tiene `cash-drawer:pay-out` retira directo, con o sin red; el cajero, con el PIN de un
     * gerente tecleado al CONFIRMAR, con el importe y el concepto a la vista. La pantalla sólo pinta este estado y llama aquí.
     */
    fun tocarRetiro() {
        if (_retiro.value != RetiroUi.Cerrado) return
        _retiro.value = when (accesoAhora()) {
            // El id local nace AQUÍ y es el de todo este retiro: la autorización del gerente se ata a él (`llaveDelRetiro`).
            AccesoAlRetiro.DIRECTO -> RetiroUi.Hoja(conPin = false, localId = UUID.randomUUID().toString())
            AccesoAlRetiro.CON_PIN -> RetiroUi.Hoja(conPin = true, localId = UUID.randomUUID().toString())
            AccesoAlRetiro.SIN_RED -> RetiroUi.Aviso(RETIRO_SIN_RED)
            AccesoAlRetiro.SOLO_GERENTE -> RetiroUi.Aviso(RETIRO_SOLO_GERENTE)
        }
    }

    /** Cómo puede retirar quien está en la sesión, AHORA: con la lista y el rol de este momento, el interruptor del PIN y la red. */
    private fun accesoAhora(): AccesoAlRetiro = accesoAlRetiro(
        puedeRetirarAhora(),
        tpvSettingsRepository.managerPinOverrideEnabled.value,
        conectividad.isOnline(),
    )

    /** «Confirmar» de la hoja. Con PIN abre el teclado; directo, registra. Un segundo toque no hace nada. */
    fun confirmarRetiro(amountCents: Int, concepto: String) {
        val hoja = _retiro.value as? RetiroUi.Hoja ?: return
        val texto = concepto.trim()
        if (hoja.ocupado || amountCents <= 0 || texto.isEmpty()) return
        // 🔴 El camino directo se vuelve a decidir al confirmar (H3): si con la hoja abierta llegó la lista vigente que quita el
        // permiso, este retiro sigue como si se hubiera abierto así (PIN, o el aviso). Lo ya autorizado por PIN no se re-evalúa.
        val acceso = if (hoja.conPin) AccesoAlRetiro.CON_PIN else accesoAhora()
        when (acceso) {
            AccesoAlRetiro.DIRECTO -> enviar(hoja, amountCents, texto, autorizacion = null, autorizadoPor = null)
            // Cada «Confirmar» vuelve a pedir el PIN: si cambió el importe, la llave también (el importe es parte de ella).
            AccesoAlRetiro.CON_PIN -> _retiro.value = RetiroUi.PidiendoPin(
                hoja.copy(conPin = true, error = null), amountCents, texto, "Retiro de ${formatMoneyFromCents(amountCents)} · $texto",
            )
            AccesoAlRetiro.SIN_RED -> _retiro.value = RetiroUi.Aviso(RETIRO_SIN_RED)
            AccesoAlRetiro.SOLO_GERENTE -> _retiro.value = RetiroUi.Aviso(RETIRO_SOLO_GERENTE)
        }
    }

    /** La sucursal cuyo dedo escucha el teclado del retiro (hz:45c542ef:D1). */
    val venueId: String? get() = secureStorage.venueId

    /**
     * El gerente teclea su PIN (o pone su dedo: [dedo], hz:45c542ef:D1, como en cualquier autorización). Lo que no sea `Granted` se
     * queda en el teclado, que ya sabe pintarlo.
     */
    suspend fun teclearPinDelRetiro(pin: String, dedo: DelDedo? = null): OverrideResult {
        val p = _retiro.value as? RetiroUi.PidiendoPin ?: return OverrideResult.Failed("Este retiro ya no espera autorización.")
        val venueId = secureStorage.venueId.orEmpty()
        val r = permissionOverrideRepository.requestToken(
            venueId, pin, PERMISO_RETIRAR, llaveDelRetiro(p.hoja.localId, p.amountCents), dedo.huellaDelPin(),
        )
        // Sólo si sigue abierto ESTE teclado: si lo cancelaron con el PIN en camino, no se manda nada.
        if (r is OverrideResult.Granted && _retiro.value === p) {
            enviar(p.hoja, p.amountCents, p.concepto, r.token, autorizadoPor = r.authorizedByName.ifBlank { "Gerente" })
        }
        // Después de mandar el retiro: lo del dedo nunca se interpone en él.
        dedoAPin?.alContestar(
            venueId, dedo, pin,
            entro = (r as? OverrideResult.Granted)?.authorizedById?.let { QuienEntro.StaffVenue(it) },
            code = (r as? OverrideResult.Failed)?.code,
            alcance = viewModelScope,
        )
        return r
    }

    /** El gerente cerró el teclado: vuelve la hoja con lo escrito, sin mandar nada. */
    fun cancelarPin() {
        (_retiro.value as? RetiroUi.PidiendoPin)?.let { _retiro.value = it.hoja }
    }

    /** Cierra la hoja o el aviso. Con el retiro registrándose no se cierra: la respuesta tiene que verse. */
    fun cerrarRetiro() {
        if ((_retiro.value as? RetiroUi.Hoja)?.ocupado == true) return
        _retiro.value = RetiroUi.Cerrado
    }

    fun descartarAvisoDelRetiro() {
        _avisoDelRetiro.value = null
    }

    /** El aviso de un papel (viejo o «Reimprimir») no tapa el «Falta sincronizarlo…» del retiro que se acaba de hacer: va debajo (hz:ae1ef5f1:D1). */
    private fun avisarDelPapel(texto: String) {
        val sinConfirmar = RETIRO_SIN_CONFIRMAR.takeIf { _avisoDelRetiro.value?.startsWith(it) == true }
        _avisoDelRetiro.value = listOfNotNull(sinConfirmar, texto).joinToString("\n\n")
    }

    private fun enviar(hoja: RetiroUi.Hoja, amountCents: Int, concepto: String, autorizacion: String?, autorizadoPor: String?) {
        // 🔴 El papel se arma ANTES de enviar (r3 #9): si otra persona entra mientras viaja el retiro, sigue siendo de quien lo hizo.
        val c = comprobanteDelRetiro(hoja.localId, amountCents, concepto, autorizadoPor)
        _retiro.value = hoja.copy(ocupado = true, error = null)
        retirosEnCurso += hoja.localId
        viewModelScope.launch {
            // Salir de Caja con el retiro ya guardado no puede dejarlo sin papel.
            withContext(NonCancellable) {
                try {
                    // 🔴 Sólo el registro puede devolver la hoja (H11). Después de `Hecho` el retiro ya existe: nada que truene después
                    // (la impresora, la recarga) la reabre para editar un retiro con la misma llave.
                    val r = try {
                        repository.addPayOut(amountCents, concepto, hoja.localId, autorizacion, c)
                    } catch (e: Exception) {
                        Log.e(TAG, "❌ Error adding pay-out: ${e.message}")
                        _retiro.value = hoja.copy(error = "No se pudo registrar el retiro de efectivo.")
                        loadCurrentSession()
                        return@withContext
                    }
                    when (r) {
                        is ResultadoDelRetiro.Hecho -> {
                            _retiro.value = RetiroUi.Cerrado
                            // Ya, sin esperar al papel (hz:ae1ef5f1:D1): si la impresora tarda, la cajera no sabía si había quedado.
                            _avisoDelRetiro.value = RETIRO_SIN_CONFIRMAR.takeUnless { r.confirmado }
                            loadCurrentSession()
                            val fallo = candadoDelPapel.withLock { imprimirYGuardar(c, reimpresion = false) }
                            if (fallo != null) _avisoDelRetiro.value = listOfNotNull(_avisoDelRetiro.value, fallo).joinToString("\n\n")
                        }
                        // El repositorio ya lo deshizo (o dejó su rechazo marcado): nada que imprimir.
                        is ResultadoDelRetiro.Rechazado ->
                            _retiro.value = hoja.copy(error = "No se registró el retiro: ${ServerErrorText.humanize(r.mensaje)}")
                    }
                } finally {
                    retirosEnCurso -= hoja.localId
                }
            }
        }
    }

    private fun comprobanteDelRetiro(localId: String, amountCents: Int, concepto: String, autorizadoPor: String?): ComprobanteDeRetiro {
        val ahora = VenueTimeZone.now()
        val hizo = nombreDeLaSesion(secureStorage)
        return ComprobanteDeRetiro(
            venueId = secureStorage.venueId.orEmpty(),
            localId = localId,
            venueName = repository.venueName,
            nombreDelAparato = tpvSettingsRepository.terminalNavigation.value.terminalName,
            fechaTexto = ahora.format(DateTimeFormatter.ofPattern("dd/MM/yyyy")),
            horaTexto = ahora.format(DateTimeFormatter.ofPattern("HH:mm")),
            concepto = concepto,
            amountCents = amountCents,
            hizo = hizo,
            rolDeQuienHizo = secureStorage.userRole?.uppercase(),
            nombreDelPuesto = secureStorage.nombreDelPuesto,
            autorizadoPor = autorizadoPor ?: hizo, // sin PIN lo autorizó quien lo hizo
        )
    }

    /**
     * Imprime el comprobante y, SÓLO si el papel salió (H10), deja de estar pendiente y se guarda para «Reimprimir». Sin impresora o con error, se queda: sale en la siguiente entrada
     * a Caja como REIMPRESIÓN. Devuelve el aviso si no salió. Va bajo [candadoDelPapel]. La impresora es la de recibos o, si no hay,
     * la integrada del aparato, como los demás recibos.
     */
    private suspend fun imprimirYGuardar(c: ComprobanteDeRetiro, reimpresion: Boolean): String? {
        val fallo = imprimir(c, reimpresion)
        if (fallo == null) {
            runCatching { comprobantes.marcarImpreso(c) }.onFailure { Log.e(TAG, "❌ No se pudo marcar impreso el comprobante: ${it.message}") }
        }
        return fallo
    }

    /** Sólo el papel: `null` si salió, o el aviso si no. Va bajo [candadoDelPapel]. */
    private suspend fun imprimir(c: ComprobanteDeRetiro, reimpresion: Boolean): String? =
        try {
            val printer = printerService.getDefaultPrinterWithHardwareFallback(PrinterRole.RECEIPT)
            if (printer == null) {
                RETIRO_SIN_IMPRESORA
            } else {
                printerService.sendPrintData(
                    RetiroTicketBuilder.build(
                        c,
                        reimpresion = reimpresion,
                        paperWidth = printer.paperWidth,
                        switchToSingleByteFirst = printer.empiezaEnUnByte, // la integrada, o la genérica con su ajuste (hz:b0c28cec:D4)
                        tablaDeAcentos = TablaDeAcentos.deGuardada(printer.tablaDeAcentos),
                        leftMarginChars = printer.leftMarginChars,
                    ),
                    printer,
                )
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ No se pudo imprimir el comprobante del retiro: ${e.message}", e)
            RETIRO_NO_SE_IMPRIMIO
        }

    /** Hay una reimpresión en curso: el botón «Reimprimir» se apaga para que un doble toque no saque dos papeles. */
    private val _reimprimiendoRetiro = MutableStateFlow(false)
    val reimprimiendoRetiro: StateFlow<Boolean> = _reimprimiendoRetiro.asStateFlow()

    /** El papel de la reimpresión salió: la pantalla lo celebra y lo apaga con [descartarRetiroReimpreso]. */
    private val _retiroReimpreso = MutableStateFlow(false)
    val retiroReimpreso: StateFlow<Boolean> = _retiroReimpreso.asStateFlow()

    fun descartarRetiroReimpreso() {
        _retiroReimpreso.value = false
    }

    /**
     * «Reimprimir» de un retiro en Movimientos (La Galeterie, 27-nov: firmaban una copia y no había cómo sacar otra, y repetían el
     * retiro). Sale el MISMO papel guardado al imprimirlo (con quién lo autorizó) y la leyenda REIMPRESIÓN. Si este aparato no lo
     * tiene (lo hizo otra caja, o es de antes de esta versión), se arma con el movimiento y sin «Autorizado por»: no se inventa.
     * Sin red funciona igual: todo es del aparato. No registra nada ni toca el dinero.
     */
    fun reimprimirRetiro(evento: CashDrawerEventEntity) {
        if (evento.type != CashDrawerEventType.PAY_OUT.name || _reimprimiendoRetiro.value) return
        val venueId = secureStorage.venueId ?: return
        _reimprimiendoRetiro.value = true
        viewModelScope.launch {
            withContext(NonCancellable) {
                try {
                    val guardado = runCatching { comprobantes.buscar(venueId, evento.id) }.getOrNull()
                    val c = guardado ?: comprobanteDelMovimiento(evento, venueId)
                    val fallo = candadoDelPapel.withLock {
                        if (guardado != null) imprimirYGuardar(c, reimpresion = true) else imprimir(c, reimpresion = true)
                    }
                    when (fallo) {
                        null -> _retiroReimpreso.value = true
                        RETIRO_SIN_IMPRESORA -> avisarDelPapel(REIMPRESION_SIN_IMPRESORA)
                        else -> avisarDelPapel(REIMPRESION_NO_SALIO)
                    }
                } finally {
                    _reimprimiendoRetiro.value = false
                }
            }
        }
    }

    /** El papel de un retiro sin comprobante guardado en este aparato, con lo que dice su fila de Caja. */
    private fun comprobanteDelMovimiento(e: CashDrawerEventEntity, venueId: String): ComprobanteDeRetiro {
        val cuando = VenueTimeZone.at(java.time.Instant.ofEpochMilli(e.createdAt))
        return ComprobanteDeRetiro(
            venueId = venueId,
            localId = e.id,
            venueName = repository.venueName,
            nombreDelAparato = null, // pudo hacerlo otra caja
            fechaTexto = cuando.format(DateTimeFormatter.ofPattern("dd/MM/yyyy")),
            horaTexto = cuando.format(DateTimeFormatter.ofPattern("HH:mm")),
            concepto = e.note?.takeIf { it.isNotBlank() } ?: "Retiro",
            amountCents = e.amountCents,
            hizo = e.staffName,
            rolDeQuienHizo = null,
            autorizadoPor = null,
        )
    }

    /**
     * 🔴 Lo que quedó sin imprimir (la app murió entre guardar el retiro y el papel, r3 #8/#10, o la impresora falló, H10): sale con
     * SUS datos y la leyenda REIMPRESIÓN, y se quita al salir. Sólo los de ESTE negocio; nunca uno que esta pantalla está imprimiendo
     * ahora mismo, ni el de un retiro que el servidor RECHAZÓ (su operación sigue marcada en la cola, H9): ése se quita sin imprimir.
     */
    private suspend fun reimprimirPendientes() = withContext(NonCancellable) {
        val venueId = secureStorage.venueId ?: return@withContext
        candadoDelPapel.withLock {
            val pendientes = runCatching { comprobantes.pendientes(venueId) }.getOrDefault(emptyList())
            val rechazados = runCatching { repository.retirosRechazados(venueId) }.getOrDefault(emptySet())
            val porImprimir = pendientes.filter { it.localId !in retirosEnCurso }
            porImprimir.filter { it.localId in rechazados }.forEach { c ->
                runCatching { comprobantes.quitar(c.venueId, c.localId) }.onFailure { Log.e(TAG, "❌ No se pudo quitar el comprobante: ${it.message}") }
            }
            // Para en el primer papel que no sale: cada intento espera su tiempo bajo este candado (y el papel de un retiro nuevo, detrás).
            // Los demás se quedan para la siguiente entrada a Caja.
            for (c in porImprimir.filter { it.localId !in rechazados }) {
                val fallo = imprimirYGuardar(c, reimpresion = true) ?: continue
                // Sin impresora no hay nada nuevo que decir (se avisó al hacer el retiro): el papel queda pendiente en silencio.
                // Si la impresora falla, se dice CUÁL retiro, nunca «quedó registrado», que suena a uno nuevo (hz:45c542ef:D5).
                if (fallo != RETIRO_SIN_IMPRESORA) {
                    avisarDelPapel(
                        "No salió el papel del retiro de ${formatMoneyFromCents(c.amountCents)} de las ${c.horaTexto} " +
                            "(${c.concepto}). Revisa la impresora: se vuelve a intentar al entrar a Caja.",
                    )
                }
                break
            }
        }
    }

    /// Returns true only when the close actually succeeded — callers must gate
    /// the daily report on this (before, the report was FABRICATED client-side
    /// and shown even when the close failed).
    /**
     * La caja que se acaba de cerrar. Su corte NO viaja aquí: la hoja lo lee de [corte], la misma fuente viva que el detalle,
     * la tarjeta y el papel (Codex llave r4 #3/#5/#6), y cambia sola cuando llega el 409 o el corte oficial.
     */
    data class CorteCerrado(
        /** La caja que se cerró (por alias, la del servidor si ya la tiene). Su corte se lee de [corte]. */
        val sessionId: String,
        /**
         * El servidor dijo que esta caja ya la había cerrado otro aparato (`YA_CERRADA`, hz:de3ca3e4:D1): este conteo no se
         * guardó. La pantalla no enseña el corte y dice [MENSAJE_CAJA_YA_CERRADA]; D6 lo usa para no pedir que se retire nada.
         */
        val yaLaHabiaCerradoOtroAparato: Boolean = false,
        /** La cuenta que confirmó la hoja (D6): sólo con fondo y con la caja cerrada por este aparato. */
        val cuenta: CuentaDelCierre? = null,
    )

    /** Lo que este aparato recuerda del «fondo para mañana», por negocio (hz:38821b26:D6). */
    private val _preferenciasDelCierre = MutableStateFlow(
        PreferenciasDelCierre.fromJson(secureStorage.venueId?.let { secureStorage.leerTexto(CierreConFondo.llaveDelCierre(it)) }),
    )
    val preferenciasDelCierre: StateFlow<PreferenciasDelCierre> = _preferenciasDelCierre.asStateFlow()

    /** Misma regla que «Retirar» (el PIN y la red no cuentan aquí): decide si el papel dice «Retira» o «Entrega al gerente». */
    fun puedeRetirarAhora(): Boolean = puedeRetirar(
        listaVigente = secureStorage.listaDePermisosVigente,
        tieneElPermiso = roleManager.hasVenuePermission(PERMISO_RETIRAR),
        rol = roleManager.role,
    )

    /** ¿El servidor rechazó el cierre de esta caja? El corte lo pregunta en cada recomposición: un rechazo tardío también quita la orden. */
    fun cierreRechazado(sessionId: String): Boolean = repository.cierreRechazado(sessionId)

    private fun guardarPreferencias(p: PreferenciasDelCierre, sucursal: String? = secureStorage.venueId) {
        _preferenciasDelCierre.value = p
        sucursal?.let { secureStorage.guardarTexto(CierreConFondo.llaveDelCierre(it), p.toJson()) }
    }

    /** La caja que se está contando: la fija la hoja de cierre al abrirse y es la que se cierra, aunque la mostrada cambie. */
    private var cajaContada: String? = null

    /** Se llama al abrir la hoja de cierre, ANTES de recargar: fija el id de la caja que se va a contar (hz:de3ca3e4:D1). */
    fun abrirHojaDeCierre() {
        cajaContada = _currentSession.value?.id
        _corteALaVista.value = null
        _hojaDeCierre.value = ++aperturas
    }

    /** El cierre va en camino: la hoja apaga su botón. Al terminar sin cerrar, se prende otra vez con el importe capturado. */
    private val _cerrandoCaja = MutableStateFlow(false)
    val cerrandoCaja: StateFlow<Boolean> = _cerrandoCaja.asStateFlow()

    /**
     * La ventana «Cerrar caja» y el corte a la vista. 🔴 Son de aquí y la pantalla sólo los pinta: cuando ella los pasaba de mano en
     * mano, un Atrás o un giro en el instante justo dejaba un cierre hecho sin su corte (hz:d07a9dd4:D2, Codex r1 a r3).
     */
    private val _hojaDeCierre = MutableStateFlow<Int?>(null)

    /** El número de esta apertura (`null` = cerrada): lo tecleado en una que terminó a medio giro no sale en la siguiente (Opus r4 #2). */
    val hojaDeCierre: StateFlow<Int?> = _hojaDeCierre.asStateFlow()
    private var aperturas = 0
    private val _corteALaVista = MutableStateFlow<CorteALaVista?>(null)
    val corteALaVista: StateFlow<CorteALaVista?> = _corteALaVista.asStateFlow()

    /** `null` = regresar del corte. */
    fun verCorte(corte: CorteALaVista?) { _corteALaVista.value = corte }

    /** Arrastrar, tocar fuera, Atrás, Esc y la X. Mientras guarda no la quita: si falla, lo contado sigue ahí. */
    fun quitarHojaDeCierre() { if (!_cerrandoCaja.value) _hojaDeCierre.value = null }

    /** Quien salió de «Caja» no encuentra al volver ni la ventana ni «Retira $…» de una caja ya cerrada. El cierre en camino sigue. */
    private fun olvidarElCierre() {
        _hojaDeCierre.value = null
        _corteALaVista.value = null
    }

    private var seGiroA: Long? = null

    /** La pantalla que nace es la misma visita, girada. `false`: es otra visita, aunque traiga guardado lo de antes. */
    fun acabaDeGirar(): Boolean = seGiroA?.let { SystemClock.elapsedRealtime() - it <= LO_QUE_TARDA_UN_GIRO_MS } == true

    /** La pantalla se va: al [gira]r, la que nace enseguida encuentra todo; si no, se olvida. */
    fun cajaSeVa(gira: Boolean) {
        seGiroA = if (gira) SystemClock.elapsedRealtime() else null
        if (!gira) olvidarElCierre()
    }

    /**
     * La pantalla nace; [restaurada] = con lo que otra guardó. 🔴 Un teléfono acostado no enseña «Caja» y al enderezarlo, quizá horas
     * después, la restaura: para entonces el corte ya no se enseña (Opus r4 #1).
     */
    fun cajaALaVista(restaurada: Boolean) {
        if (!restaurada) olvidarElCierre() else if (!acabaDeGirar()) _corteALaVista.value = null
    }

    /**
     * Lo que llama la hoja. 🔴 Corre aquí y no en la pantalla: girar la destruye, cortaba la espera y salía «No se pudo cerrar la caja»
     * de un cierre que ya iba en camino. Sin la ventana no hace nada: quien ya la quitó no confirmó.
     */
    fun cerrarCaja(actualAmountCents: Int, note: String?, fondoCents: Int?) {
        if (_hojaDeCierre.value == null) return
        viewModelScope.launch {
            // 🔴 Sólo hay corte si el cierre se registró, y se arma con lo que quedó DESPUÉS de que el servidor contestó.
            val cerrada = closeSession(actualAmountCents, note, fondoCents) ?: return@launch
            // Si otro aparato ya la había cerrado no hay corte que enseñar: el aviso lo dice (errorMessage).
            if (_hojaDeCierre.value != null && !cerrada.yaLaHabiaCerradoOtroAparato) {
                _corteALaVista.value = CorteALaVista(cerrada.sessionId, cerrada.cuenta, puedeRetirar = puedeRetirarAhora())
            }
            _hojaDeCierre.value = null
        }
    }

    /** `null` = no se pudo cerrar; el motivo queda en [errorMessage]. Un segundo toque con el cierre en vuelo no hace nada. */
    suspend fun closeSession(actualAmountCents: Int, note: String?, fondoCents: Int? = null): CorteCerrado? {
        if (!_cerrandoCaja.compareAndSet(expect = false, update = true)) return null
        // La sesión puede vencer durante el cierre y borrar la sucursal: se toma la de ahora, antes de tocar la red.
        val sucursal = secureStorage.venueId
        return try {
            cerrarLaCajaContada(actualAmountCents, note, fondoCents)
        } finally {
            // Después del cierre (que ya se escribió) y en toda salida, también sin caja contada.
            recordarLoConfirmado(fondoCents, sucursal)
            _cerrandoCaja.value = false
        }
    }

    /** Lo último que la persona confirmó en la hoja, sea cual sea el desenlace. Recordar es comodidad: nunca vuelve error un cierre. */
    private fun recordarLoConfirmado(fondoCents: Int?, sucursal: String?) {
        runCatching {
            val antes = _preferenciasDelCierre.value
            guardarPreferencias(
                if (fondoCents != null) PreferenciasDelCierre(prendido = true, fondoCents = fondoCents) else antes.copy(prendido = false),
                sucursal,
            )
        }.onFailure { Log.e(TAG, "❌ No se pudieron guardar las preferencias del cierre: ${it.message}") }
    }

    private suspend fun cerrarLaCajaContada(actualAmountCents: Int, note: String?, fondoCents: Int?): CorteCerrado? {
        val caja = cajaContada ?: run {
            errorMessage.value = "No hay una caja abierta en este aparato."
            return null
        }
        return try {
            // El desenlace viene del cierre mismo, no de releer Room: un sync en medio reescribe la fila (hz:de3ca3e4:D1).
            val cuenta = fondoCents?.let { CuentaDelCierre(actualAmountCents, it) }
            val notaDelCierre = if (cuenta != null) CierreConFondo.notaDelCierre(note, cuenta) else note
            val resultado = repository.closeSession(caja, actualAmountCents, notaDelCierre) ?: run {
                errorMessage.value = "La caja que contabas ya no está abierta en este aparato. Revisa la caja y vuelve a contar."
                return null
            }
            val fila = resultado.caja
            val yaCerrada = resultado.laCerroOtroAparato
            // Se marca vista ESTA caja cuando el cajero cierre el aviso ([cerrarAviso]), no antes.
            if (yaCerrada) mostrarAvisoDeCajaYaCerrada(fila.id)
            // Sólo se quita de la pantalla si es la que se ve: si el sondeo trajo otra a media hoja, ésa sigue. Con el candado: una
            // relectura que ya iba a la mitad termina antes y no vuelve a enseñar abierta la caja recién cerrada.
            candadoDeLaRelectura.withLock {
                if (_currentSession.value?.id == caja || _currentSession.value?.id == fila.id) {
                    _currentSession.value = null
                    _events.value = emptyList()
                    _expectedAmountCents.value = 0
                }
            }
            cajaContada = null
            Log.d(TAG, if (yaCerrada) "🔒 La caja ${fila.id} ya la había cerrado otro aparato" else "✅ Session closed")
            // La orden de retirar sólo vale si lo guardado ES lo que se contó aquí: otro aparato la cerró, el servidor rechazó el
            // cierre, o el repositorio terminó un cierre anterior de la cola (con SU conteo y SU nota) la invalidan.
            val cierreBueno = !yaCerrada && !repository.cierreRechazado(caja) && !repository.cierreRechazado(fila.id) &&
                fila.actualAmountCents == actualAmountCents &&
                (cuenta == null || CierreConFondo.cuentaDeLaNota(fila.closingNote) == cuenta)
            val cuentaValida = cuenta?.takeIf { cierreBueno }
            CorteCerrado(sessionId = fila.id, yaLaHabiaCerradoOtroAparato = yaCerrada, cuenta = cuentaValida)
        } catch (e: CashDrawerRepository.CierreNoGuardado) {
            // Codex llave r4 #4: no se cerró nada; la caja sigue abierta y la hoja sigue en pantalla para intentarlo otra vez.
            Log.e(TAG, "❌ El cierre no quedó guardado en la cola")
            errorMessage.value = MENSAJE_CIERRE_NO_GUARDADO
            null
        } catch (e: Exception) {
            Log.e(TAG, "❌ Error closing session: ${e.message}")
            errorMessage.value = "No se pudo cerrar la caja. Intenta de nuevo."
            null
        }
    }

    // MARK: - Helpers

    /** Las ventas en efectivo EXACTAS de la caja abierta (sin el redondeo de efectivo, que va aparte: [redondeoALaVista]). */
    fun cashSalesTotal(): Int {
        return _events.value
            .filter { it.type == CashDrawerEventType.CASH_SALE.name }
            .sumOf { it.amountCents - it.roundingCents }
    }

    /**
     * Redondeo de efectivo de la caja abierta («Redondeo de efectivo $0.08»), con el MISMO candado que «Ventas»: sin
     * `cash-drawer:view-expected` no se enseña (con las ventas reconstruiría el esperado). null = no se enseña (o es 0).
     */
    fun redondeoALaVista(): Int? = _events.value
        .filter { it.type == CashDrawerEventType.CASH_SALE.name }
        .sumOf { it.roundingCents }
        .takeIf { it != 0 && puedeVerEsperado }

    fun payInsTotal(): Int {
        return _events.value
            .filter { it.type == CashDrawerEventType.PAY_IN.name }
            .sumOf { it.amountCents }
    }

    fun payOutsTotal(): Int {
        return _events.value
            .filter { it.type == CashDrawerEventType.PAY_OUT.name }
            .sumOf { it.amountCents }
    }

    /** Nombre del local, para el encabezado del corte impreso. */
    val venueName: String get() = repository.venueName

    // MARK: - Imprimir el corte

    /**
     * Resultado de intentar imprimir el corte. Se expone como estado para que la
     * pantalla diga qué pasó: el botón antes sólo lanzaba un Toast de "no
     * disponible" que además en la Sunmi queda detrás de la pantalla del cliente,
     * o sea que para el cajero el botón simplemente no hacía nada.
     */
    sealed interface PrintCorteResult {
        data class Success(val wasPartial: Boolean) : PrintCorteResult
        data class Failure(val reason: String) : PrintCorteResult
    }

    private val _printCorteResult = MutableStateFlow<PrintCorteResult?>(null)
    val printCorteResult: StateFlow<PrintCorteResult?> = _printCorteResult.asStateFlow()

    private val _isPrintingCorte = MutableStateFlow(false)
    val isPrintingCorte: StateFlow<Boolean> = _isPrintingCorte.asStateFlow()

    fun clearPrintCorteResult() {
        _printCorteResult.value = null
    }

    /**
     * 🔴 Un toque, un papel (hz:ddfcd1d0:D2). La guarda se toma al ENTRAR, para el corte de caja y para el parcial, y se suelta
     * cuando el papel ya salió (o falló). Antes el parcial marcaba «Imprimiendo…» después de preguntarle al servidor: dos toques
     * seguidos imprimían dos papeles, y el primero que terminaba volvía a habilitar el botón con el otro todavía en curso.
     * Mientras una impresión del corte está en curso, otro toque no hace nada.
     */
    private val corteEnCurso = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun unCorteALaVez(imprimir: suspend () -> Unit) {
        if (!corteEnCurso.compareAndSet(false, true)) return
        _isPrintingCorte.value = true
        // Se suelta al TERMINAR el trabajo, haya corrido o no: si se cancela antes de arrancar, un `finally` adentro nunca corre
        // y la guarda se quedaría tomada (Codex r3).
        viewModelScope.launch { imprimir() }.invokeOnCompletion {
            _isPrintingCorte.value = false
            corteEnCurso.set(false)
        }
    }

    /**
     * Imprime el corte de caja en la impresora de recibos.
     *
     * El desglose por método sale de [tenders] (lo que mandó el server, con TODOS
     * los métodos). Si viene vacío —sin conexión— se imprime sólo el efectivo y
     * se dice en el papel, porque un corte que afirma "Tarjeta $0.00" cuando en
     * realidad no pudo consultar es peor que uno incompleto y honesto.
     */
    fun printCorte(
        sessionId: String,
        tenders: List<CashDrawerRepository.TenderRow>?,
        venueName: String,
    ) = unCorteALaVez {
        // 🔴 Codex llave r4 #6: el papel sale de la MISMA fuente que la pantalla, leída al imprimir: la fila y SUS movimientos juntos.
        // Si mientras se veía llegó el corte oficial, sale el oficial completo, nunca su conteo con los movimientos viejos.
        val corte = corte(sessionId).first()
        if (corte == null) {
            _printCorteResult.value = PrintCorteResult.Failure("No se encontró esta caja en el aparato.")
            return@unCorteALaVez
        }
        imprimirElCorte(
            session = corte.caja,
            events = corte.movimientos,
            tenders = tenders,
            venueName = venueName,
            isPartial = false,
            sinConfirmar = corte.estado.porConfirmar,
            cierreRechazado = corte.estado.rechazado,
            noRegistrada = corte.estado.noRegistrada,
            textoSinConteo = corte.estado.textoSinConteo,
            conteoNoGuardado = corte.estado.conteoNoGuardado,
            firmado = corte.firmaDelServidor,
            llegoDespues = corte.llegoDespues,
        )
    }

    private val _cargandoLlegoDespues = MutableStateFlow(false)
    /** «Ver más» esperando su página: el botón se apaga y otro toque no lanza otra petición. */
    val cargandoLlegoDespues: StateFlow<Boolean> = _cargandoLlegoDespues.asStateFlow()

    private val _masLlegoDespues = MutableStateFlow<PaginasDeMas?>(null)
    /** Los renglones de «Ver más» ya leídos, sólo en memoria; la pantalla los pega con [LlegoDespues.enPantalla]. */
    val masLlegoDespues: StateFlow<PaginasDeMas?> = _masLlegoDespues.asStateFlow()

    /**
     * «Ver más» de «Llegó después» (B9) sobre el bloque [guardado] que se ve. Una a la vez. Codex v12 clientes r4 B1: la página sólo
     * agrega renglones y avanza el cursor EN MEMORIA; el total y la diferencia siguen siendo los del bloque guardado, y el disco no cambia.
     */
    fun verMasLlegoDespues(sessionId: String, guardado: LoQueLlegoDespues) {
        val cursor = LlegoDespues.enPantalla(guardado, _masLlegoDespues.value, sessionId).siguiente ?: return
        if (!_cargandoLlegoDespues.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                val pagina = repository.paginaDeLlegoDespues(sessionId, cursor) ?: return@launch
                val antes = _masLlegoDespues.value?.takeIf { it.sessionId == sessionId && it.base == guardado }
                if (LlegoDespues.enPantalla(guardado, antes, sessionId).siguiente != cursor) return@launch
                _masLlegoDespues.value = PaginasDeMas(
                    sessionId, guardado, antes?.movimientos.orEmpty() + pagina.movimientos, pagina.siguiente,
                )
            } finally {
                _cargandoLlegoDespues.value = false
            }
        }
    }

    private var redDelCorte: Pair<String, Boolean>? = null

    /**
     * Codex v12 clientes r4 B2: con un corte CERRADO abierto, al VOLVER la red (sin red → con red) corre la misma sincronización del
     * historial que al elegir «Historial»; así llega su «Llegó después» nuevo. Abrirlo ya con red no pide nada de más.
     */
    fun redDelCorteCambio(sessionId: String, enLinea: Boolean, cerrada: Boolean) {
        val antes = redDelCorte?.takeIf { it.first == sessionId }?.second
        redDelCorte = sessionId to enLinea
        if (cerrada && enLinea && antes == false) loadHistory()
    }

    /** Plan v12 §9: «Última actividad de Barra: 20:45» de las otras cajas calladas, para la hoja de «Cerrar caja». Vacía si falla. */
    suspend fun actividadDeOtrosAparatos(): List<String> = repository.aparatosSinConectar()

    /** hz:0e9fdf20:D24, para la misma hoja: el esperado de aquí no trae lo que se quedó sin respuesta (Codex código r1 #3). */
    val anticiposPorRevisar: Flow<List<String>> =
        anticipos?.let { a -> a.todos.map { a.porRevisar(secureStorage.venueId) } } ?: flowOf(emptyList())

    /** El papel del corte, ya dentro de la guarda de [unCorteALaVez]. */
    private suspend fun imprimirElCorte(
        session: CashDrawerSessionEntity,
        events: List<CashDrawerEventEntity>,
        tenders: List<CashDrawerRepository.TenderRow>?,
        venueName: String,
        // Corte PARCIAL: se saca con la caja todavía abierta para revisar el turno a
        // media jornada. No cierra nada, no cuenta el dinero y no arroja diferencia
        // — sólo dice cuánto DEBERÍA haber en el cajón en este momento.
        isPartial: Boolean,
        /** El corte no se pudo confirmar con el servidor: el papel lo dice. */
        sinConfirmar: Boolean,
        cierreRechazado: Boolean = false,
        noRegistrada: Boolean = false,
        textoSinConteo: String = CorteTicketBuilder.SIN_CONTEO,
        conteoNoGuardado: String? = null,
        firmado: Boolean = false,
        llegoDespues: com.avoqado.pos.cashdrawer.data.LoQueLlegoDespues? = null,
    ) {
        val printer = printerService.getDefaultPrinter(PrinterRole.RECEIPT)
        if (printer == null) {
            _printCorteResult.value = PrintCorteResult.Failure(
                "No hay impresora de tickets en esta caja. Agrégala en Más › Impresoras y cajón.",
            )
            return
        }

        try {
            // Las dos consultas opcionales van A LA VEZ: sus topes no se suman.
            val categorias = viewModelScope.async { categoriasParaElCorte(session, isPartial) }
            val valesSinCobrar = valesSinCobrarParaElCorte(session)
            val ventasPorCategoria = categorias.await()
            val data = CorteTicketBuilder.build(
                session = session,
                nombreDeLaCaja = runCatching { repository.nombreDeLaCaja(session.cajaId) }.getOrNull(),
                textoSinConteo = textoSinConteo,
                conteoNoGuardado = conteoNoGuardado,
                events = events,
                // Con la red lenta, el desglose del corte cerrado pudo llegar a la pantalla durante esa espera.
                tenders = tenders ?: _desgloses.value[llaveDelCorte(session)]?.filas.takeIf { !isPartial },
                venueName = venueName,
                paperWidth = printer.paperWidth,
                isPartial = isPartial,
                showExpected = !isPartial || puedeVerEsperado, // conteo ciego también en el ticket del corte parcial
                // La integrada de Sunmi necesita el cambio a un solo byte o el
                // papel sale en blanco; la genérica china, con su ajuste. Mismo criterio que `escposFor`.
                switchToSingleByteFirst = printer.empiezaEnUnByte,
                tablaDeAcentos = com.avoqado.pos.printing.data.model.TablaDeAcentos.deGuardada(printer.tablaDeAcentos),
                leftMarginChars = printer.leftMarginChars,
                sinConfirmar = sinConfirmar,
                cierreRechazado = cierreRechazado,
                noRegistrada = noRegistrada,
                valesSinCobrar = valesSinCobrar,
                firmado = firmado,
                llegoDespues = llegoDespues,
                ventasPorCategoria = ventasPorCategoria,
            )
            printerService.sendPrintData(data, printer)
            _printCorteResult.value = PrintCorteResult.Success(isPartial)
            Log.d(TAG, "✅ Corte${if (isPartial) " parcial" else ""} impreso en ${printer.name}")
        } catch (e: Exception) {
            Log.e(TAG, "❌ No se pudo imprimir el corte: ${e.message}", e)
            _printCorteResult.value = PrintCorteResult.Failure(
                "No se pudo imprimir: ${e.message ?: "revisa que la impresora esté encendida y conectada"}",
            )
        }
    }

    /**
     * Los vales por área sin cobrar que van en el papel de este corte (hz:ddfcd1d0:D2). Salen del «Cierre del día» del
     * servidor (los emitidos HOY en todo el negocio), se piden frescos al imprimir y sólo van en el corte de una caja de hoy
     * ([com.avoqado.pos.cashdrawer.data.EndOfDaySummary.valesParaElCorte]).
     *
     * `null` = la sección no sale: el negocio no usa vales, el corte es de otro día, no hay conexión, el servidor no contestó
     * en [TOPE_VALES_DEL_CORTE_MS] o el usuario cambió de sucursal mientras se esperaba. Las reglas, en [valesSinCobrarDelCorte].
     *
     * Se pregunta por la sucursal de la CAJA del corte ([CashDrawerSessionEntity.venueId]), no por la activa.
     */
    private suspend fun valesSinCobrarParaElCorte(session: CashDrawerSessionEntity): com.avoqado.pos.cashdrawer.data.ValesDelDia? {
        val sucursal = session.venueId.ifBlank { secureStorage.venueId.orEmpty() }
        return valesSinCobrarDelCorte(
            alcance = viewModelScope,
            enLinea = conectividad.isConnected.value && conectividad.isServerReachable.value,
            cierreMillis = session.closedAt ?: System.currentTimeMillis(),
            sucursalDelCorte = sucursal,
            sucursalActiva = { secureStorage.venueId },
        ) { repository.getEndOfDayDe(it) }
    }

    /**
     * Corte PARCIAL de la caja en curso: lo que el operador saca a media jornada
     * para revisar cómo va el turno sin cerrarlo.
     *
     * Trae el desglose fresco desde la apertura hasta AHORA antes de imprimir —
     * usar el que quedó cacheado imprimiría una foto vieja, y el punto de una
     * lectura parcial es justamente saber cómo va en este momento. Si la consulta
     * falla (sin red) igual se imprime con el efectivo local, que es dato bueno:
     * negarse a imprimir sería peor que imprimir un corte honestamente parcial.
     */
    fun printPartialCorte(
        session: CashDrawerSessionEntity,
        events: List<CashDrawerEventEntity>,
    ) {
        unCorteALaVez {
            // 🔴 El papel se archiva: antes de imprimirlo se le pregunta al servidor, o sale sin el
            // egreso del reembolso o la venta de la terminal que sólo él conoce. Sin red se imprime
            // con lo que hay y el ticket lo DICE.
            val confirmado = sincronizarOUsarLaQueVa()
            val frescos = runCatching { repository.getEvents(session.id) }.getOrDefault(events)
            loadCurrentSession()
            // Codex r1 #4 (17-nov): si mientras esperaba otro aparato cerró la caja, la consulta termina en su cierre. «Hasta ahora»
            // sumaba los cobros de la caja siguiente: el servidor suma los pagos de la sucursal en esa ventana.
            val cierre = runCatching { repository.getSession(session.id) }.getOrNull()?.closedAt
            val hasta = cierre ?: System.currentTimeMillis()
            // `null` si no se pudo consultar — NUNCA `emptyList()`, que significa "no hubo cobros".
            val tenders = runCatching {
                // M5 (revisión de la Task 15): el corte es de ESTA sesión; no se deduce por su hora de apertura.
                repository.getTenderBreakdown(session.openedAt, hasta, sesionId = session.id)
            }.getOrNull()
            // hz:nube0000:na12fc7f: la impresión NUNCA escribe en la pantalla ni toca su reintento. Si su lectura salió bien (hay red),
            // la pantalla del parcial vuelve a leer por SU camino, para que pantalla y papel no se queden distintos (Codex r1 #6).
            if (tenders != null) {
                loadTenderBreakdown(llaveDelCorte(session), session.openedAt, cierre, session.id)
                loadCategorias(llaveDelCorte(session), session.id)
            }
            imprimirElCorte(
                session = session,
                events = frescos,
                tenders = tenders,
                venueName = venueName,
                isPartial = true,
                sinConfirmar = !confirmado,
            )
        }
    }


}

/**
 * hz:nube0000:na12fc7f: el desglose por método de pago de UN corte. [filas] `null` = no se pudo consultar; [consultando] = hay una
 * lectura en vuelo (y entonces [filas] es `null`).
 */
data class DesgloseDelCorte(val filas: List<CashDrawerRepository.TenderRow>?, val consultando: Boolean = false)

/**
 * La llave de un corte: la caja y su hora de cierre, o «parcial» con la caja abierta. El parcial y el definitivo de la misma caja
 * son cortes distintos; el fin del parcial («ahora») no entra en la llave porque cambia en cada lectura (Codex r5 #1 de #266).
 */
fun llaveDelCorte(session: CashDrawerSessionEntity): String = "${session.id}|${session.closedAt ?: "parcial"}"

/** El corte dice «Consultando…»: todavía no tiene lectura suya, o hay una en vuelo. */
fun estaConsultando(desglose: DesgloseDelCorte?): Boolean = desglose == null || desglose.consultando

/** Espejo EXACTO del permiso del server que gobierna el back-office de turnos. */
const val PERMISO_VER_ESPERADO = "cash-drawer:view-expected"
val ROLES_VER_ESPERADO = setOf("MANAGER", "ADMIN", "OWNER", "SUPERADMIN")

/** Espejo EXACTO del permiso del server que deja retirar efectivo de la caja (retiro con gerente). */
const val PERMISO_RETIRAR = "cash-drawer:pay-out"
val ROLES_RETIRAR = setOf("MANAGER", "ADMIN", "OWNER", "SUPERADMIN")

/** Lo que la pantalla de Caja pinta del retiro (retiro con gerente). */
sealed interface RetiroUi {
    data object Cerrado : RetiroUi
    /** La hoja. [localId] es el de ESTE retiro: la autorización del gerente se ata a él. */
    data class Hoja(val conPin: Boolean, val localId: String, val ocupado: Boolean = false, val error: String? = null) : RetiroUi
    /** El teclado del gerente sobre la hoja, con lo que va a autorizar ([etiqueta]). */
    data class PidiendoPin(val hoja: Hoja, val amountCents: Int, val concepto: String, val etiqueta: String) : RetiroUi
    /** No se puede retirar desde aquí (sin red, o sólo un gerente): se dice y no se abre nada. */
    data class Aviso(val texto: String) : RetiroUi
}

private const val RETIRO_SIN_RED =
    "Sin conexión. Para retirar necesitas el PIN de un gerente, y eso requiere internet. El efectivo se queda en la caja."
private const val RETIRO_SOLO_GERENTE =
    "Sólo un gerente puede retirar efectivo. Pídele que lo haga con su usuario, o que el dueño active el PIN de gerente en el panel."
/** hz:29f1cd57:D3: sale por cualquier «no confirmado» (sin red, SERVIDOR lento o con error): no dice que falta internet, porque aquí no se sabe. */
private const val RETIRO_SIN_CONFIRMAR = "Retiro registrado. Falta sincronizarlo: se envía solo, no lo repitas."
private const val RETIRO_NO_SE_IMPRIMIO = "El retiro quedó registrado, pero no se imprimió el comprobante."
private const val RETIRO_SIN_IMPRESORA = "El retiro quedó registrado, pero no hay impresora de tickets en esta caja."
private const val REIMPRESION_NO_SALIO = "No se pudo reimprimir el retiro. Revisa la impresora y vuelve a intentarlo."
private const val REIMPRESION_SIN_IMPRESORA = "No se pudo reimprimir el retiro: no hay impresora de tickets en esta caja."
