package com.avoqado.pos.tables.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.cashdrawer.data.codigoDeNegocio
import com.avoqado.pos.core.data.lan.Apertura
import com.avoqado.pos.core.data.lan.LeaseOutcome
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.data.network.sinConfirmarTrasAutorizar
import com.avoqado.pos.core.domain.PinAtado
import com.avoqado.pos.core.domain.pinAtado
import com.avoqado.pos.onlineorders.data.OnlineOrdersRepository
import com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.ReceiptData
import com.avoqado.pos.tables.data.ApiFuenteDeVersiones
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.FloorPlanRepository
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.data.gesto
import com.avoqado.pos.tables.data.TablesVersionPoller
import com.avoqado.pos.tables.domain.FloorLayout
import com.avoqado.pos.tables.domain.FloorLayoutBuilder
import com.avoqado.pos.tables.domain.LlavesDeMesa
import com.avoqado.pos.tables.domain.TextosDeMesaConPin
import com.avoqado.pos.tables.domain.etiqueta
import com.avoqado.pos.tables.domain.etiquetaDeCuenta
import com.avoqado.pos.tables.domain.mesaSeleccionada
import com.avoqado.pos.tables.domain.etiquetaDeMesa
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject
import kotlin.math.round

sealed interface TableActionState {
    data object Idle : TableActionState
    data object Working : TableActionState
    data class Error(val message: String) : TableActionState
    data class Success(val message: String) : TableActionState
    /**
     * D48: el Hub contestó que OTRA caja tiene esta mesa. La hoja dice «Ocupada en otra caja» y su botón «Intentar de nuevo» (antes:
     * «Libre» en verde y «Abrir mesa y ordenar» junto al aviso rojo). Cerrar la hoja o volver a elegir la mesa la regresa a [Idle].
     */
    data class OcupadaEnOtraCaja(val quien: String) : TableActionState {
        val message: String get() = "$quien está atendiendo esta mesa en otro dispositivo"
    }
}

/**
 * Permisos 4e-5 (hz:1c2e2347:D7): la cuenta con nombre que se está abriendo. Su [localOrderId] nace con la hoja: lo comparten el PIN del
 * gerente, las fichas que se prueben y el `OPEN_TABLE`. [autorizacion] es el token de ese PIN (`null` = quien opera tiene el permiso) y
 * [sello], la sesión que la empezó. [tipo]: cómo se entrega (hz:0dc01bdd:D3).
 */
class CuentaConNombre(val nombre: String, val localOrderId: String, val autorizacion: String?, val sello: Long, val tipo: String = "DINE_IN")

/**
 * TABLE_SERVICE (PRO) — floor plan + table lifecycle. Opening a table (or
 * adding to it) starts an ORDERING [TableSession] and opens the DEDICATED
 * TableOrderScreen (grid + check panel); paying uses the NORMAL payment flow
 * against the table's existing order (register PAYING seam). This ViewModel
 * owns the floor state, the session hand-offs and the pre-bill print.
 */
@HiltViewModel
class TablesViewModel @Inject constructor(
    val repository: TableServiceRepository,
    val planManager: com.avoqado.pos.core.domain.PlanManager,
    val tableSession: TableSession,
    private val printerService: PrinterService,
    private val secureStorage: SecureStorage,
    private val syncOutbox: com.avoqado.pos.core.data.sync.SyncOutbox,
    private val lanHub: com.avoqado.pos.core.data.lan.LanHubService,
    private val floorPlanRepository: FloorPlanRepository,
    private val roleManager: com.avoqado.pos.core.domain.RoleManager,
    versionSource: ApiFuenteDeVersiones,
    /**
     * La caja abierta al abrir una mesa SIN red (efectivo sin red en el turno correcto, 21-oct-2026): su `OPEN_TABLE` la
     * lleva para que la cuenta nazca en el turno de esa caja aunque suba tarde. Ver [openTableOffline].
     */
    private val cashDrawerRepository: com.avoqado.pos.cashdrawer.data.CashDrawerRepository,
    /** D5 · B2b (piloto): sin red, una mesa del servidor se cobra desde su cuenta (la foto vive ahí), no desde el plano. */
    private val connectivityMonitor: com.avoqado.pos.core.util.ConnectivityMonitor? = null,
    /** D6: las cajas que se ven por el WiFi (sólo lectura, para [avisoDeIsla]). */
    private val transporteLan: com.avoqado.pos.core.data.lan.TransporteLan? = null,
    /** D6: el disco de las cajas recordadas del D12 (sólo lectura, para [avisoDeIsla]). */
    private val payloadCache: com.avoqado.pos.core.data.local.PayloadCache? = null,
    /** D62: el efectivo de cada cuenta en la cola de COBROS de este aparato («Unir mesas» no junta una cuenta con un abono sin subir). */
    private val efectivoEnColaDeCobros: com.avoqado.pos.payment.data.CashPaymentRepository? = null,
    /** D62: los borradores, para reconocer el id local con que nació una cuenta (su abono pudo guardarse con él). */
    private val draftStore: com.avoqado.pos.tables.data.TableRoundDraftStore? = null,
    /** Los dos, el PIN de gerente en «+ Abrir cuenta» (permisos 4e-5): sin ellos (pruebas viejas) está apagado. */
    ajustes: TpvSettingsRepository? = null,
    coordinador: ManagerOverrideCoordinator? = null,
) : ViewModel() {

    /** D62: dónde se lee el borrador al revisar las cuentas que se unen (las pruebas lo corren en su propio hilo). */
    internal var discoParaFusionar: kotlin.coroutines.CoroutineContext = kotlinx.coroutines.Dispatchers.IO

    private var generacion = 0L
    private var mutacionesEnVuelo = 0
    private fun bloqueoDeSaldo(vId: String, ids: Set<String>, revisarSaldo: Boolean = true): String? {
        if (vId != venueId) return "La cuenta cambió. Vuelve a abrirla."
        return if (revisarSaldo && ids.any {
            com.avoqado.pos.giftcards.domain.SolicitudesDeTarjeta.cuentaTrabada(secureStorage.giftCardRequestsJson, vId, it)
        }) com.avoqado.pos.giftcards.domain.TextosDeTarjetas.COMPROBANDO_COBRO else null
    }
    private suspend fun <T> mutarCuenta(vId: String, ids: Set<String>, revisarSaldo: Boolean = true,
        /** hz:dcc82294:D6: quién lo tocó ([quienToca]). Un lote sigue aunque entre otra persona: lo que falte saldría a nombre de ella. */
        quien: Pair<Long, String?>? = null,
        bloque: suspend () -> Result<T>): Result<T> {
        (bloqueoDeSaldo(vId, ids, revisarSaldo) ?: com.avoqado.pos.tables.domain.ENTRO_OTRA_PERSONA.takeIf { quien != null && quienToca() != quien })
            ?.let { return Result.failure(IllegalStateException(it)) }
        return mutar { bloque() }
    }

    private fun quienToca(): Pair<Long, String?> = tableSession.contextoActual() to secureStorage.userId

    /** hz:dcc82294:D6: lo que el plano dice de [TableSession.avisos]. */
    private val lector = com.avoqado.pos.tables.data.LectorDeAvisos(tableSession.avisos)
    val numeroDelMensaje: StateFlow<Int> get() = lector.numero

    private suspend fun <T> mutar(bloque: suspend () -> T): T {
        generacion++; mutacionesEnVuelo++
        try { return bloque() }
        finally { mutacionesEnVuelo--; generacion++ }
    }

    internal suspend fun prepararPreCuenta(table: DiningTable): com.avoqado.pos.tables.data.OrderDetail? {
        val order = table.primaryCheck ?: run { enSuHoja(table, TableActionState.Error("La mesa no tiene cuenta abierta")); return null }
        val vId = venueId ?: return null
        val epoch = generacion
        val contextoAlSalir = tableSession.contextoActual()
        if (mutacionesEnVuelo > 0) { enSuHoja(table, TableActionState.Error("La cuenta se está actualizando. Intenta en un momento.")); return null }
        val revisionAlSalir = tableSession.revisionParaPreCuenta(vId, setOf(order.id))
        val ids = tableSession.idsParaPreCuenta(vId, order.id)
        val workBefore = try { syncOutbox.trabajoSinResolverDeLaOrden(vId, ids) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
        val initialReason = when {
            tableSession.revisionParaPreCuenta(vId, ids) != revisionAlSalir || tableSession.contextoActual() != contextoAlSalir || venueId != vId || generacion != epoch || mutacionesEnVuelo > 0 || cuentaVigente(table) != order.id -> "La cuenta se está actualizando. Intenta en un momento."
            workBefore == null -> "No se pudo revisar si esta mesa tiene cambios sin sincronizar. Intenta de nuevo."
            workBefore.intents > 0 -> avisoDePreCuentaConCambios(workBefore)
            order.isProvisional || revisionAlSalir == null -> "Abre esta cuenta para revisar el saldo antes de imprimir la precuenta."
            else -> null
        }
        if (initialReason != null) { enSuHoja(table, TableActionState.Error(initialReason)); return null }
        val detail = repository.getOrderDetail(vId, order.id).getOrNull()
        if (detail == null || detail.id != order.id) {
            enSuHoja(table, TableActionState.Error("La cuenta no se pudo leer del servidor: la precuenta sale cuando vuelva la conexión."))
            return null
        }
        val work = try { syncOutbox.trabajoSinResolverDeLaOrden(vId, ids + detail.otrasLlaves) } // hz:b7db38c8:D2
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
        if (tableSession.revisionParaPreCuenta(vId, ids) != revisionAlSalir || tableSession.contextoActual() != contextoAlSalir || venueId != vId || generacion != epoch || mutacionesEnVuelo > 0 || cuentaVigente(table) != order.id) {
            enSuHoja(table, TableActionState.Error("La cuenta se está actualizando. Intenta en un momento."))
            return null
        }
        val motivo = motivoParaNoImprimirPreCuenta(true, detail, order.id, true, false, work)
        if (motivo != null) { enSuHoja(table, TableActionState.Error(motivo)); return null }
        return detail
    }


    init {
        // Hub LAN (PREMIUM OFFLINE_LAN_HUB): se enciende al entrar al plano,
        // que es el único lugar donde reparte algo. Si el plan no lo incluye o
        // no hay venue todavía, no arranca y el POS trabaja como isla — que es
        // el comportamiento de siempre, no una degradación.
        if (planManager.hasFeature("OFFLINE_LAN_HUB")) {
            lanHub.start()
        }
    }

    val tables: StateFlow<List<DiningTable>> = repository.tables
    val isLoading: StateFlow<Boolean> = repository.isLoading
    /** hz:133bb4b6:D2: la carga falló y no hay nada guardado de esta sucursal (null = cargó). Getter: los repositorios simulados no lo piden. */
    val falloSinMesas: StateFlow<com.avoqado.pos.core.data.network.FalloDeLectura?> get() = repository.falloSinMesas
    /** Colores de mesa por tiempo de la sucursal (null = sin colores). Getter: las pruebas con el repositorio simulado no lo piden. */
    val tableTimeColors: StateFlow<com.avoqado.pos.tables.data.TableTimeColors?> get() = repository.tableTimeColors

    // MARK: - Plano (spec 2026-10-09)

    /** Uno por pantalla: el «servidor viejo» se recuerda sólo durante esta visita. Se maneja sólo desde el hilo principal. */
    private val poller = TablesVersionPoller(repository, floorPlanRepository, versionSource)

    /** Pestañas, mesas puestas, elementos, «sin acomodar» y la lista del teléfono, armados de mesas + plano. */
    // La versión del plano que anuncian las mesas se asigna ANTES de publicarlas (Task 5) y también se observa: con ella el
    // armador sabe si el plano guardado está atrasado (C6), y una lista de mesas IGUAL no re-emite, así que sin observarla la
    // vista provisional de un fallo parcial se quedaba aunque las versiones ya coincidieran (auditoría Codex, hallazgo 1).
    // Perezoso y sólo mientras alguien lo mira: Cobrar y la cuenta de la mesa también crean este ViewModel y no dibujan el
    // plano. Arranca armado con lo que ya hay en memoria (sin un primer cuadro vacío al volver a Mesas).
    val layout: StateFlow<FloorLayout> by lazy {
        combine(repository.tables, floorPlanRepository.plan, repository.floorPlanVersionFromTablesFlow) { t, p, v ->
            FloorLayoutBuilder.build(t, p, v)
        }
            .flowOn(Dispatchers.Default)
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5_000),
                FloorLayoutBuilder.build(repository.tables.value, floorPlanRepository.plan.value, repository.floorPlanVersionFromTables),
            )
    }

    /**
     * D6 (hz:e5ee98bc:D6): «este aparato no ve a las otras cajas por el WiFi» ([AvisoDeIsla]). Sólo lo pinta el plano: ningún botón
     * lo lee. Perezoso y sólo mientras alguien lo mira, como [layout] (Cobrar y la cuenta también crean este ViewModel).
     */
    val avisoDeIsla: StateFlow<String?> by lazy {
        val transporte = transporteLan
        val cache = payloadCache
        if (transporte == null || cache == null) return@lazy MutableStateFlow<String?>(null).asStateFlow()
        // Codex r1 #5: `replayExpirationMillis = 0` ⇒ al detenerse vuelve a «sin línea»; al regresar al plano no se entrega el `true`
        // de la visita anterior.
        AvisoDeIsla.flujo(
            peers = transporte.peers,
            yo = { transporte.deviceId },
            hubDelNegocio = { planManager.hasFeature("OFFLINE_LAN_HUB") },
            recordadas = { venueId?.let { AvisoDeIsla.recordadas(cache, it, transporte.deviceId, System.currentTimeMillis()) }.orEmpty() },
            meDeclaran = lanHub.cajasQueLeDeclaran,
        ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), null)
    }

    private val _rememberedTab = MutableStateFlow<String?>(null)

    /** La pestaña de área que este aparato dejó abierta en este venue (spec §4.2). */
    val rememberedTab: StateFlow<String?> = _rememberedTab.asStateFlow()

    fun selectTab(key: String) {
        _rememberedTab.value = key
        venueId?.let { secureStorage.setFloorAreaTab(it, key) }
    }

    /** Sólo decide si se ve el aviso «Arma el plano en tu computadora…» cuando no hay plano. */
    val canConfigureTables: Boolean
        get() = roleManager.canConfigureTables

    /**
     * Aviso para el mesero, por el Snackbar del plano.
     *
     * Las acciones masivas informan aquí su resultado ("3 anuladas, 1 falló").
     * Iban en Toast, que el sistema dibuja FUERA de la app: en una Sunmi con
     * pantalla de cliente no hay garantía de en cuál de las dos aparece, y un
     * resultado de dinero que nadie ve es peor que no informar.
     */
    private val _actionMessage = MutableStateFlow<String?>(null)
    val actionMessage: StateFlow<String?> = _actionMessage.asStateFlow()

    fun showMessage(text: String) = poner(text)

    /** El mensaje del plano. [dice] = los avisos que se leen en él: los del gesto que habla, si habla uno. */
    private fun poner(texto: String, error: Boolean = false, aviso: Boolean = false, hint: String? = null,
        dice: Set<com.avoqado.pos.tables.data.AvisosDeMesa.Aviso> = lector.mios()) {
        lector.seDice(dice)
        _actionMessage.value = texto
        _actionIsError.value = error
        _actionEsAviso.value = aviso
        _actionHint.value = hint
    }

    /** Ola 8: un aviso neutral («Se aplicará al sincronizar»): ni la palomita del éxito ni el círculo rojo del fallo. */
    fun showAviso(text: String) = poner(text, aviso = true)

    private val _actionEsAviso = MutableStateFlow(false)
    val actionEsAviso: StateFlow<Boolean> = _actionEsAviso.asStateFlow()

    /**
     * Un FALLO se ve como fallo (círculo rojo), no con el mismo aviso gris de
     * "Cuentas unidas". Espejo de `TableOrderViewModel.showError`.
     *
     * @param hint qué HACER. El motivo dice qué pasó; con fila en la caja lo que
     *   hace falta es el siguiente movimiento.
     */
    fun showError(text: String, hint: String? = null,
        /** hz:a3cf9914:D28: el fallo de la operación. Si se mandó con el PIN y perdió la respuesta, gris y se recarga el plano. */
        causa: Throwable? = null) {
        if (causa?.sinConfirmarTrasAutorizar() == true) { avisarSinConfirmar(); return }
        poner(text, error = true, hint = hint)
    }

    /**
     * hz:a3cf9914:D28: lo que se mandó con el PIN del gerente y perdió la respuesta. No se sabe si el SERVIDOR lo hizo: no es un
     * fallo (gris) y el plano se recarga para enseñar cómo quedó. Lo decide cada resultado, sin bandera (r5 #2).
     */
    private fun avisarSinConfirmar() {
        // El aviso que dejó el gesto ya dice de qué mesa es (hz:4df35876:D1): puede haber otra hoja abierta.
        showAviso(lector.mios().map { it.texto }.distinct().joinToString("\n").ifEmpty { com.avoqado.pos.tables.domain.NO_SE_PUDO_CONFIRMAR })
        venueId?.let { vId -> viewModelScope.launch { repository.refresh(vId) } }
    }

    /** El fallo de una acción del plano ([TableActionState.Error]); con la [causa] sin confirmar (D28), aviso gris y recarga. */
    private fun errorDelPlano(text: String, causa: Throwable? = null,
        /** hz:dcc82294:D6: la hoja donde se tocó. Si ya hay otra abierta, la de otra no se toca. */
        mesa: String? = _selectedTableId.value, cuenta: String? = _selectedOrderId.value) {
        if (causa?.sinConfirmarTrasAutorizar() == true) {
            soltarLaHoja(mesa, cuenta)
            avisarSinConfirmar()
            return
        }
        // Eso se lee en la hoja de SU cuenta. Si la cerró, abrió otra, ya dice otro «no» o la cuenta ya no está en el plano, lo dice el plano.
        val hoja = selectedTable()
        if (hojaLibrePara(mesa, cuenta) && lector.mios().all { aviso -> hoja?.primaryCheck?.id == aviso.orderId || hoja?.openOrders.orEmpty().any { it.id == aviso.orderId } }) {
            _actionState.value = TableActionState.Error(text)
            lector.dichos()
        } else {
            soltarLaHoja(mesa, cuenta)
            if (lector.mios().isEmpty()) { // no llegó a mandarse: no hay aviso que lo diga después
                val de = (mesaSeleccionada(tables.value, mesa, cuenta) ?: mesaSeleccionada(tables.value, mesa, null))?.takeIf { _selectedTableId.value != null }?.let { "${it.etiqueta}: " }
                showError(de.orEmpty() + text)
            }
        }
    }

    /**
     * ¿Lo de esa cuenta se puede decir en la hoja abierta? Es la suya (dos cuentas de «Sin mesa» pueden compartir ficha: ahí la distingue la
     * cuenta) y no hay un «no» leyéndose. Cada acción pone «Trabajando…» al empezar, así que ese «no» es de otra: sólo lo quita la persona.
     */
    private fun hojaLibrePara(mesa: String?, cuenta: String?): Boolean =
        _selectedTableId.value == mesa && _selectedOrderId.value.let { it == null || it == cuenta } && _actionState.value !is TableActionState.Error

    /** Terminó lo que se tocó en esa hoja: deja de verse «Trabajando…». Si ya hay otra hoja abierta, o un «no» en ésta, se queda. ¿Lo hizo? */
    private fun soltarLaHoja(mesa: String?, cuenta: String?): Boolean =
        (_selectedTableId.value == null || hojaLibrePara(mesa, cuenta)).also { if (it) _actionState.value = TableActionState.Idle }

    /**
     * Cómo quedó lo que se tocó en la hoja de [table] (la precuenta, la cortesía de un producto). Si ya hay otra abierta, o en ésta se lee un
     * «no», ahí taparía lo de otra cuenta: lo que falló lo dice el plano.
     */
    private fun enSuHoja(table: DiningTable, estado: TableActionState) {
        if (_selectedTableId.value == null || hojaLibrePara(table.id, table.primaryCheck?.id)) _actionState.value = estado
        else if (estado is TableActionState.Error) showError("${table.etiqueta}: ${estado.message}")
    }

    private val _actionIsError = MutableStateFlow(false)
    val actionIsError: StateFlow<Boolean> = _actionIsError.asStateFlow()

    private val _actionHint = MutableStateFlow<String?>(null)
    val actionHint: StateFlow<String?> = _actionHint.asStateFlow()

    /** El mensaje se quitó. [mensaje] y [numero] = el que se estaba enseñando: si ya llegó otro encima, ése se queda (hz:dcc82294:D6, auditoría r3 #5). */
    fun consumeActionMessage(mensaje: String? = null, numero: Int = lector.numero.value) {
        if (numero != lector.numero.value || (mensaje != null && mensaje != _actionMessage.value)) return
        lector.seLeyo()
        _actionMessage.value = null
        decirLoPendiente()
    }

    /** D26 (hz:0c7658c1:D26): las mesas borradas en el panel con cuenta viva que el plano debe avisar («Ver» abre «Sin acomodar»). */
    private val _mesasBorradas = MutableStateFlow<Set<String>>(emptySet())
    val mesasBorradas: StateFlow<Set<String>> = _mesasBorradas.asStateFlow()

    /**
     * Lo llama el plano de la tablet cada vez que cambia «Sin acomodar» (el teléfono no: ahí la mesa sigue en la lista de su área). Sólo
     * con las mesas de la sucursal activa ya cargadas (Codex r1 #1: al cambiar de sucursal el plano arranca con las de la anterior).
     */
    fun avisarMesasBorradas(sinAcomodar: List<DiningTable>) {
        val vId = venueId ?: return
        if (repository.sucursalCargada != vId) return
        val nuevas = com.avoqado.pos.tables.domain.MesaBorrada.nuevas(vId, sinAcomodar, com.avoqado.pos.tables.domain.MesaBorrada.avisadasEnEsteAparato)
        if (nuevas.isNotEmpty()) _mesasBorradas.value = _mesasBorradas.value + nuevas
    }

    fun consumeMesasBorradas() {
        _mesasBorradas.value = emptySet()
    }

    private val _selectedTableId = MutableStateFlow<String?>(null)
    val selectedTableId: StateFlow<String?> = _selectedTableId.asStateFlow()

    /** Cuenta con nombre (Arreglo #3): la hoja de una tarjeta de ficha es la de SU cuenta, no la principal de la ficha. */
    private val _selectedOrderId = MutableStateFlow<String?>(null)
    val selectedOrderId: StateFlow<String?> = _selectedOrderId.asStateFlow()

    private val _actionState = MutableStateFlow<TableActionState>(TableActionState.Idle)
    val actionState: StateFlow<TableActionState> = _actionState.asStateFlow()

    private val _revisandoConCajas = MutableStateFlow(false)
    /** Hub D3: el árbitro pidió esperar mientras se abre una mesa libre (el botón dice «Revisando con las otras cajas…»). */
    val revisandoConCajas: StateFlow<Boolean> = _revisandoConCajas.asStateFlow()

    private var aperturaGeneration = 0L

    /**
     * Hub D3 (spec §3.1): el intento de abrir una mesa LIBRE que sigue en curso y su ticket del Hub. Este VM es el único dueño del
     * ticket y lo termina por id, nunca por mesa. [comprometida]: ya activó su sesión o empezó a escribir la apertura sin red; desde
     * ahí abandonarlo dejaría la mesa sin quién la declare o una sesión viva sin navegar, así que termina como siempre. Sólo en Main.
     */
    private class AperturaEnCurso(val ticket: Apertura) { var comprometida = false }
    private var aperturaEnCurso: AperturaEnCurso? = null
    private var pollJob: Job? = null

    private val venueId: String? get() = secureStorage.venueId

    // MARK: - Lifecycle

    fun startPolling() {
        quitarLoQueSobra()
        if (pollJob?.isActive == true) return
        pollJob = viewModelScope.launch {
            // WINDOWS: al minimizar no se deja de consultar; volver a verse la ventana cuenta igual que volver al plano.
            launch { com.avoqado.pos.onlineorders.data.VentanaALaVista.aLaVista.collect { if (it) quitarLoQueSobra() } }
            // D20: el aviso sale junto con el cambio del plano, no en la siguiente vuelta (en la D3 tardaba ~9 s).
            launch { repository.tables.collect { decirLoPendiente() } }
            // hz:dcc82294:D6: y el de un cambio, en cuanto llega.
            launch { tableSession.avisos.cambios.collect { decirLoPendiente() } }
            var enPantalla: String? = null
            while (isActive) {
                val vId = venueId
                if (vId != null && vId == enPantalla) {
                    // Cada 10 s, sólo «¿cambió algo?»; se baja sólo lo que cambió (spec §4.1).
                    poller.consultar(vId)
                } else if (vId != null) {
                    // Al entrar —o si cambió la sucursal—: lo guardado de inmediato, luego /tables y (si cambió o falta)
                    // /floor-plan. Nunca se sigue consultando la sucursal anterior (enmienda A8).
                    enPantalla = vId
                    _rememberedTab.value = secureStorage.floorAreaTab(vId)
                    poller.entrar(vId)
                }
                decirLoPendiente()
                delay(POLL_MS)
            }
        }
    }

    /** El plano vuelve a verse: lo que decía ya se leyó en la mesa, o ya subió (hz:dcc82294:D6). */
    private fun quitarLoQueSobra() {
        if (lector.yaSobra()) _actionMessage.value = null
        decirLoPendiente()
    }

    /**
     * Lo que nadie ha terminado de leer: los cambios de las cuentas que dejó la mesa al cerrarse (Ola 9 r13 #3, hz:dcc82294:D6) y, hz:14c40593:D4,
     * un cobro que al subir quedó en otra cuenta. Espera a que se quite el mensaje que esté: ninguno tapa a otro. Los de otra sucursal, allá.
     */
    private fun decirLoPendiente() {
        if (_actionMessage.value != null) return
        // D20 (hz:0c7658c1:D20): en rojo, las mesas que salieron del plano porque el SERVIDOR rechazó su apertura sin red. Van solas, con su
        // «qué hacer»: lo demás se dice en cuanto se quita.
        repository.tomarAvisoDeAperturasRechazadas(venueId)?.let { (texto, queHacer) ->
            return poner(texto, error = true, hint = queHacer, dice = emptySet())
        }
        val falta = lector.pendiente { it.venueId == null || it.venueId == venueId } ?: return
        poner(falta.texto, error = falta.esRechazo, aviso = !falta.esRechazo, dice = falta.avisos)
    }

    fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    /** El botón de refrescar: mesas y plano completos, sin mirar versiones. */
    fun refresh() {
        viewModelScope.launch { venueId?.let { poller.refrescarTodo(it) } }
    }

    // MARK: - Selection

    fun selectTable(tableId: String?, orderId: String? = null) {
        abrirCuentaGen++ // la hoja de «+ Abrir cuenta» ya no está: su intento que no ha abierto se abandona
        _selectedTableId.value = tableId
        _selectedOrderId.value = orderId
        // La hoja sigue mostrando la mesa que se está abriendo, o el intento ya está comprometido: sigue («Abriendo...»).
        val enCurso = aperturaEnCurso
        if (enCurso != null && (tableId == enCurso.ticket.tableId || enCurso.comprometida)) return
        abandonarApertura() // cerrar la hoja (`selectTable(null)`) u otra mesa
        _actionState.value = TableActionState.Idle
    }

    /**
     * Hub D3 (Codex plan r1 #4 y r2 R2-3): la hoja ya no muestra el intento de abrir (se cerró, se eligió otra mesa o la mesa salió del
     * plano). Se abandona EN EL ACTO, en este orden: el botón vuelve a «Abrir mesa y ordenar» (sin `desistir()`, que exige la misma
     * generación), deja de decir «Revisando…», sube la generación (un éxito o fallo tardío de `openTable` o de la apertura sin red ya
     * no activa sesión) y el ticket se termina por id. No espera a `openTable` ni cancela su corrutina: cortarla a media apertura sin
     * red partiría su escritura. Su `finally` repite el `terminarApertura` sin efecto.
     */
    private fun abandonarApertura() {
        // Comprometido: no se toca (termina y navega; su ticket se suelta en cuanto la sesión declara la mesa).
        if (aperturaEnCurso?.comprometida == true) return
        if (_actionState.value is TableActionState.Working) _actionState.value = TableActionState.Idle
        _revisandoConCajas.value = false
        aperturaGeneration++
        aperturaEnCurso?.let { lanHub.terminarApertura(it.ticket) }
        aperturaEnCurso = null
    }

    fun selectedTable(): DiningTable? = mesaSeleccionada(tables.value, _selectedTableId.value, _selectedOrderId.value)

    /**
     * La cuenta sobre la que actúa [table] en el plano de AHORA: en una tarjeta de ficha, SU cuenta mientras siga abierta (Arreglo #3: la
     * otra cuenta de la misma ficha no la cambia); en una mesa del plano, su principal, como siempre.
     */
    private fun cuentaVigente(table: DiningTable): String? = repository.tables.value.firstOrNull { it.id == table.id }?.let { f ->
        val suya = table.primaryCheck?.id
        if (table.isTabSlot) suya?.takeIf { id -> f.openOrders.any { it.id == id } || f.primaryCheck?.id == id } else f.primaryCheck?.id
    }

    // MARK: - Session hand-offs (Square-style)

    /**
     * Free table → open it on the server, activate an ORDERING session and let
     * the caller navigate to the normal Cobrar screen (grid + modifiers). The
     * cart's CTA becomes "Enviar a cocina" while the session is active.
     */
    fun openTableAndStartOrdering(table: DiningTable, covers: Int,
        /** Cuenta con nombre: la ficha se abre SIEMPRE por la cola (Arreglo #1), con este nombre y como visita nueva. */
        cuentaNueva: CuentaConNombre? = null,
        /** Cuenta con nombre (Arreglo #2): si el Hub dice que otra caja tiene la ficha, en vez del aviso se prueba la siguiente. */
        siOcupada: (() -> Unit)? = null,
        onReady: () -> Unit,
    ) {
        val vId = venueId ?: return
        // Double-tap guard: one open in flight at a time (avoids opening twice).
        if (_actionState.value is TableActionState.Working) return
        val original = tableSession.current()
        val sessionEpoch = tableSession.contextoActual()
        // Codex código r2 H3: el valor solo no basta (null → otra cuenta → null vuelve a ser «igual»); también cuántas veces se entró.
        val entradas = tableSession.entradasActuales()
        val apertura = ++aperturaGeneration
        fun vigente(expected: TableSession.Active?) = apertura == aperturaGeneration && venueId == vId && !entroOtraSesion(cuentaNueva) &&
            tableSession.contextoActual() == sessionEpoch && tableSession.entradasActuales() == entradas && tableSession.current() == expected
        fun vigenteAbierta(expected: TableSession.Active): Boolean {
            val current = tableSession.current() ?: return false
            return apertura == aperturaGeneration && venueId == vId && tableSession.contextoActual() == sessionEpoch &&
                current.tableId == expected.tableId && current.mode == expected.mode && current.idsDeLaOrden.any { it in expected.idsDeLaOrden }
        }
        fun desistir() {
            if (apertura == aperturaGeneration && _actionState.value is TableActionState.Working) _actionState.value = TableActionState.Idle
        }
        _actionState.value = TableActionState.Working
        viewModelScope.launch {
            if (!vigente(original)) { desistir(); return@launch }
            // 🛰️ Hub D3: pedir la mesa ANTES de abrirla. Sin internet esto es lo único que impide que dos meseros abran la misma
            // mesa a la vez — el server no se entera hasta el replay. El ticket de ESTE intento se pide antes de esperar y se termina
            // en TODA salida (el `finally`). Si no hay hub (isla), se sigue igual que siempre: el hub PREVIENE conflictos, no
            // autoriza ventas, así que jamás puede frenar un cobro.
            val ticket = lanHub.abrirApertura(
                tableId = table.id,
                staffId = secureStorage.selectedStaffIdForCurrentVenue.orEmpty(),
                staffName = secureStorage.selectedStaffNameForCurrentVenue
                    ?: secureStorage.userFirstName.orEmpty(),
            )
            // Codex código r1 #2: el ticket se suelta EN CUANTO la sesión de la mesa la declara (con y sin red), no tras el refresco: si
            // no, seguía declarando esta mesa aunque el mesero ya hubiera entrado a otra y salido. El `finally` es la red de seguridad.
            var ticketVivo = true
            var alSalir: (() -> Unit)? = null
            fun soltarTicket() {
                if (ticketVivo) { ticketVivo = false; lanHub.terminarApertura(ticket) }
            }
            val enCurso = AperturaEnCurso(ticket).also { aperturaEnCurso = it }
            // La hoja deja de dibujarse si la mesa sale del plano: se abandona. Sólo cuenta la ausencia con la carga terminada (Codex
            // código r1 #4): una lista vacía mientras carga no dice nada, pero el repositorio también publica una vacía DEFINITIVA.
            val vigilante = launch {
                combine(tables, isLoading) { lista, cargando -> !cargando && lista.none { it.id == table.id } }.first { it }
                if (aperturaEnCurso === enCurso) abandonarApertura()
            }
            try {
                val lease = try {
                    lanHub.esperarApertura(ticket, alEsperar = {
                        if (apertura == aperturaGeneration) _revisandoConCajas.value = true
                    }) { vigente(original) }
                } catch (e: kotlinx.coroutines.CancellationException) { throw e
                } catch (e: Exception) {
                    android.util.Log.w("TablesViewModel", "🏝️ El hub falló al esperar la mesa: se abre como isla", e)
                    LeaseOutcome.NoHub // ante la duda, isla
                }
                if (apertura == aperturaGeneration) _revisandoConCajas.value = false // ya contestó: ahora «Abriendo...»
                if (!vigente(original)) { desistir(); return@launch }
                if (lease is LeaseOutcome.Taken) {
                    if (siOcupada != null) { _actionState.value = TableActionState.Idle; alSalir = siOcupada; return@launch }
                    _actionState.value = TableActionState.OcupadaEnOtraCaja(lease.holderName)
                    return@launch
                }

                // D8: si este aparato soltó sin red una cuenta de esta mesa y su cobro sigue en la cola, la nueva sale por la MISMA cola,
                // detrás de él (en línea, el SERVIDOR la metería en la cuenta anterior mientras ésta no suba), como visita nueva.
                // Cuenta con nombre (Arreglo #1): una ficha va SIEMPRE por la cola como visita nueva —una sola identidad por toque; con red la
                // cola manda al instante y su huella cubre la respuesta perdida—; si otra caja ya la ocupó, el SERVIDOR la abre junto a la otra.
                val visitaNueva = cuentaNueva != null || repository.abrirComoVisitaNueva(vId, table.id)
                (if (visitaNueva) Result.failure(DetrasDeLaCuentaSoltada())
                else mutar { repository.openTable(vId, table.id, covers) }).fold(
                    onSuccess = { order ->
                        if (!vigente(original)) { desistir(); return@launch }
                        val opened = TableSession.Active(
                                tableId = table.id,
                                tableNumber = table.number,
                                areaName = table.areaName,
                                orderId = order.id,
                                orderNumber = order.orderNumber ?: order.id.takeLast(4),
                                version = order.version,
                                totalCents = 0,
                                mode = TableSession.Mode.ORDERING,
                                esFicha = table.isTabSlot,
                        )
                        if (!tableSession.startIfCurrent(opened, original, vId, sessionEpoch, entradas)) { desistir(); return@launch }
                        enCurso.comprometida = true // la sesión ya declara la mesa: cerrar la hoja ya no la suelta
                        soltarTicket()
                        repository.refresh(vId)
                        if (!vigenteAbierta(opened)) { desistir(); return@launch }
                        _actionState.value = TableActionState.Idle
                        _selectedTableId.value = null
                        onReady()
                    },
                    onFailure = { e ->
                        if (!vigente(original)) { desistir(); return@launch }
                        // Offline-first Corte B: sin red la mesa se abre PROVISIONAL —
                        // intent al outbox (write-ahead), folio particionado, sesión
                        // con UUID local que el ack promoverá al id del server.
                        // Errores de NEGOCIO (403/409/4xx) NO abren offline.
                        if (isNetworkError(e) && !e.sinConfirmarTrasAutorizar()) {
                            var aperturaLocal: TableSession.Active? = null
                            try {
                                val opened = openTableOffline(vId, table, covers, original, sessionEpoch, entradas, visitaNueva, cuentaNueva,
                                    onActivated = { aperturaLocal = it; soltarTicket() }, sigueOriginal = { vigente(original) },
                                    alComprometer = { enCurso.comprometida = true })
                                if (opened == null || !vigenteAbierta(opened)) { desistir(); return@launch }
                                _actionState.value = TableActionState.Idle
                                _selectedTableId.value = null
                                onReady()
                            } catch (e: kotlinx.coroutines.CancellationException) { throw e
                            } catch (_: Exception) {
                                if (!vigente(original) && aperturaLocal?.let { vigenteAbierta(it) } != true) { desistir(); return@launch }
                                _actionState.value = TableActionState.Error("No se pudo guardar la mesa en este aparato. Libera espacio e inténtalo de nuevo.")
                            }
                        } else {
                            errorDelPlano(friendlyTableError(e, "No se pudo abrir la mesa"), e)
                        }
                    },
                )
            } finally {
                vigilante.cancel()
                if (aperturaEnCurso === enCurso) { aperturaEnCurso = null; _revisandoConCajas.value = false }
                // En el éxito ya se soltó justo después de `startIfCurrent` (la sesión declara la mesa ANTES: sin hueco). Aquí, toda otra salida.
                soltarTicket()
                alSalir?.invoke() // la siguiente ficha, ya con este intento cerrado
            }
        }
    }

    /** Apertura provisional sin red (el server la confirma en el replay). */
    private suspend fun openTableOffline(vId: String, table: DiningTable, covers: Int,
        original: TableSession.Active?, sessionEpoch: Long, entradas: Long, visitaNueva: Boolean, cuentaNueva: CuentaConNombre?,
        onActivated: (TableSession.Active) -> Unit, sigueOriginal: () -> Boolean, alComprometer: () -> Unit): TableSession.Active? {
        val localOrderId = cuentaNueva?.localOrderId ?: UUID.randomUUID().toString()
        val nombreDeCuenta = cuentaNueva?.nombre
        // 🔴 La caja abierta AHORA va en el `OPEN_TABLE` (efectivo sin red en el turno correcto, Codex r4 #1): la cuenta nace en
        // el turno de esa caja aunque suba tarde. Leerla no puede impedir abrir la mesa: si falla, sale sin caja, como hoy.
        val caja = try {
            cashDrawerRepository.getOpenSession()?.id?.takeIf { it.isNotBlank() }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
        val folio = syncOutbox.nextLocalFolio(vId)
        // La tarjeta de «Sin mesa» dice quién la abrió (la de una mesa del plano, como hoy).
        val mesero = if (table.isTabSlot) (secureStorage.selectedStaffNameForCurrentVenue ?: secureStorage.userFirstName)
            ?.takeIf { it.isNotBlank() } else null
        if (!sigueOriginal()) return null
        alComprometer() // a partir de la escritura, partirla dejaría la mesa a medias: el intento ya no se abandona
        val autor = secureStorage.userId // quien tocó; si otra persona entra con su PIN mientras se espera el plano, no se escribe (r5 #2)
        // Colores de mesa por tiempo: UNA lectura del reloj, la misma en la cola y en la tarjeta del plano.
        val abiertaEn = System.currentTimeMillis()
        val opened = TableSession.Active(
                tableId = table.id,
                tableNumber = table.number,
                areaName = table.areaName,
                orderId = localOrderId,
                orderNumber = folio,
                version = 1,
                totalCents = 0,
                mode = TableSession.Mode.ORDERING,
                isProvisional = true,
                localOrderId = localOrderId,
                // Arreglo #9: el nombre desde el toque (tarjeta, comanda, MARCHAR, precuenta y ticket dicen «Juan» sin red).
                esFicha = table.isTabSlot,
                nombreDeCuenta = nombreDeCuenta,
                meseroNombre = mesero,
        )
        val payload = kotlinx.serialization.json.buildJsonObject {
                put("tableId", kotlinx.serialization.json.JsonPrimitive(table.id))
                put("covers", kotlinx.serialization.json.JsonPrimitive(covers))
                put("localOrderId", kotlinx.serialization.json.JsonPrimitive(localOrderId))
                caja?.let { put("cashDrawerSessionId", kotlinx.serialization.json.JsonPrimitive(it)) }
                // D8: la mesa la soltó sin red este aparato tras cobrarla: el SERVIDOR no mete esta cuenta en ninguna otra de la mesa.
                if (visitaNueva) put("visitaNueva", kotlinx.serialization.json.JsonPrimitive(true))
                // Cuenta con nombre: «Nombre de la cuenta» (el SERVIDOR lo recorta y acepta de 1 a 30).
                nombreDeCuenta?.let { put("customerName", kotlinx.serialization.json.JsonPrimitive(it)) }
                // Codex r5 #5: el plano rearma desde aquí la tarjeta de una cuenta con nombre que una versión anterior encoló sin ella (desde
                // D16 entran juntas); el SERVIDOR no los lee.
                if (nombreDeCuenta != null) {
                    put("folioLocal", kotlinx.serialization.json.JsonPrimitive(folio))
                    mesero?.let { put("meseroNombre", kotlinx.serialization.json.JsonPrimitive(it)) }
                }
                // Permisos 4e-5: el PIN del gerente viaja dentro; el SERVIDOR lo gasta al abrir la cuenta, aunque suba horas después.
                cuentaNueva?.autorizacion?.let { put("autorizacion", kotlinx.serialization.json.JsonPrimitive(it)) }
            }
        // D16 (hz:0c7658c1:D16): la fila `OPEN_TABLE` y la tarjeta del plano en UNA transacción: si la app muere a la mitad, no queda
        // ninguna (la mesa sigue libre y no hay nada en la cola) o quedan las dos. Antes eran dos escrituras y entre ellas la mesa salía
        // libre con su apertura en la cola. Si falla, no quedó nada: el `catch` de quien llama lo dice.
        mutar {
            repository.markTableOccupiedLocally(table.id, covers, vId, opened, abiertaEn) { tarjeta ->
                // La cola sólo compara la persona: si entró otra sesión mientras se esperaba el plano, este PIN no se encola.
                check(!entroOtraSesion(cuentaNueva)) { "Cambió la sesión. Vuelve a abrir la cuenta." }
                syncOutbox.enqueue(vId, com.avoqado.pos.core.data.sync.SyncIntentTypes.OPEN_TABLE, payload, createdAtLocal = abiertaEn,
                    expectedActorStaffId = autor, tarjetaDelPlano = tarjeta)
                cuentaNueva?.let { encolarSuTipo(vId, it, autor) }
            }
        }
        cuentaNueva?.let(::quedoEnLaCola)
        // D16 r6 #1: la escritura termina aunque se cierre la pantalla (NonCancellable); si se cerró, no se activa ni se navega y quien
        // llama suelta el ticket del Hub (`desistir`): queda como r2-H3 (ocupada por esta caja; el `OPEN_TABLE` la abrirá al reproducirse).
        if (kotlinx.coroutines.currentCoroutineContext()[Job]?.isActive == false) return null
        // Codex código r2 H3: si se entró a otra cuenta mientras se escribía, no se activa ni se navega; el plano ya dice la verdad
        // (ocupada por esta caja) y el `OPEN_TABLE` abrirá la cuenta al reproducirse.
        if (!tableSession.startIfCurrent(opened, original, vId, sessionEpoch, entradas)) return null
        onActivated(opened)
        android.util.Log.w("TablesViewModel", if (nombreDeCuenta != null) "🧾 Cuenta sin mesa abierta por la cola en ${table.number} (folio $folio)"
            else "📴 ${etiquetaDeMesa(table.number)} abierta OFFLINE (folio $folio)")
        return opened
    }

    /**
     * hz:0dc01bdd:D3 (Codex r1 #1): «Ana · Recoger». El tipo va por la cola, justo detrás de su apertura y a nombre de quien la abrió: directo
     * por internet llegaría antes de que el SERVIDOR conozca la cuenta, y desde su pantalla se perdería si el MESERO ya entró a otra. La
     * apertura ya quedó guardada: si esto falla, la cuenta abre «En el local» y su pastilla lo dice; nunca «No se pudo guardar la mesa».
     */
    private suspend fun encolarSuTipo(vId: String, cuenta: CuentaConNombre, autor: String?) {
        if (cuenta.tipo == "DINE_IN" || secureStorage.userId != autor) return
        try {
            syncOutbox.enqueue(vId, "UPDATE_DETAILS", kotlinx.serialization.json.buildJsonObject {
                put("localOrderId", kotlinx.serialization.json.JsonPrimitive(cuenta.localOrderId))
                put("orderType", kotlinx.serialization.json.JsonPrimitive(cuenta.tipo))
            })
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            android.util.Log.w("TablesViewModel", "No se guardó el tipo de la cuenta nueva: ${e.message}")
        }
    }

    // MARK: - Cuenta con nombre (fichas de barra, 27-nov)

    /**
     * El intento de «+ Abrir cuenta» vigente. Sube con cada intento nuevo y con cada `selectTable` (cerrar la hoja, elegir otra mesa): un
     * intento viejo que sigue leyendo la cola o esperando al SERVIDOR (`ensure`) ya no abre ni navega. Sólo en Main.
     */
    private var abrirCuentaGen = 0L

    /** Con `tables:update` (Codex r5 #4) nunca se pide PIN; sin él, cada cuenta lleva el suyo. */
    val puedeAbrirCuenta: Boolean get() = roleManager.canUpdateTables

    private val pin = pinAtado(coordinador, ajustes, secureStorage, connectivityMonitor)

    /**
     * Permisos 4e-5 (hz:1c2e2347:D7): «+ Abrir cuenta» se ofrece con el permiso o con «PIN de gerente» prendido, y aparece o se va solo
     * cuando el dueño lo cambia. Un cambio de permisos no lo mueve: por eso la pantalla mira también [puedeAbrirCuenta] cada vez que se
     * pinta. Perezoso, como [layout].
     */
    val muestraAbrirCuenta: StateFlow<Boolean> by lazy {
        (ajustes?.managerPinOverrideEnabled ?: MutableStateFlow(false))
            .map { puedeAbrirCuenta || pin.prendido() }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), puedeAbrirCuenta || pin.prendido())
    }

    /** La hoja de «+ Abrir cuenta»: vive aquí para que girar la tableta con el teclado del gerente abierto no pierda lo escrito. */
    internal val hojaDeCuenta = HojaDeCuenta()

    /** El `localOrderId` de la cuenta de la hoja. Cambia al abrir la hoja otra vez y al quedar abierta la cuenta. */
    private var idDeLaCuenta = UUID.randomUUID().toString()

    /** Toca «+ Abrir cuenta»: la hoja sale en blanco y es otra cuenta, sin el PIN de la anterior. */
    fun empezarAbrirCuenta() {
        selectTable(null)
        idDeLaCuenta = UUID.randomUUID().toString()
        pin.olvidarTodo()
        hojaDeCuenta.empezar()
    }

    /** Como la hoja de una mesa libre: cerrarla abandona la apertura que todavía no se comprometió. */
    fun cerrarAbrirCuenta() {
        hojaDeCuenta.abierta = false
        selectTable(null)
    }

    /**
     * ¿La sesión ya no es la que empezó [cuenta], con PIN o con el permiso? Entonces no se encola ni se toca la pantalla: nacería a nombre de
     * quien entró. `false` al abrir una mesa del plano, que no es una [CuentaConNombre].
     */
    private fun entroOtraSesion(cuenta: CuentaConNombre?): Boolean = cuenta != null && pin.sello() != cuenta.sello

    /** Su `OPEN_TABLE` ya está en la cola: aquí, y sólo aquí, su PIN se da por usado y la hoja pasa a otra cuenta. */
    private fun quedoEnLaCola(cuenta: CuentaConNombre) {
        pin.olvidar(LlavesDeMesa.abrirCuenta(cuenta.localOrderId))
        if (idDeLaCuenta == cuenta.localOrderId) idDeLaCuenta = UUID.randomUUID().toString()
    }

    /**
     * «+ Abrir cuenta»: elige la ficha libre de menor número —sin cuenta viva, sin una apertura propia pendiente en la cola y que el Hub
     * no niegue (máx. [MAX_FICHAS_NEGADAS])— y la abre por el camino de abrir mesa de hoy, SIEMPRE por la cola (Arreglo #1), con el nombre.
     * Sin fichas libres: con red le pide más al SERVIDOR una vez; sin red, [SIN_FICHAS_SIN_RED] y no se encola nada (Arreglo #2). Desde
     * el toque la hoja dice «Abriendo...» (`Working`), también mientras se espera al SERVIDOR o al gerente.
     *
     * Permisos 4e-5 (hz:1c2e2347:D7): sin `tables:update`, antes de elegir ficha un gerente pone su PIN, atado a la cuenta de esta hoja.
     * Si cancela, la hoja sigue con lo escrito.
     */
    fun abrirCuenta(nombre: String, comensales: Int, tipo: String = "DINE_IN", onReady: () -> Unit = {}) {
        val limpio = nombre.trim().take(MAX_NOMBRE_DE_CUENTA)
        val vId = venueId ?: return
        if (limpio.isEmpty() || _actionState.value is TableActionState.Working) return
        // Codex r5 #4: el mismo permiso que abrir una mesa (`tables:update`). Se mira antes: `autorizar` contesta igual si el gerente canceló
        // que si el PIN está apagado.
        if (!puedeAbrirCuenta && !pin.prendido()) { _actionState.value = TableActionState.Error(SIN_PERMISO_PARA_ABRIR_CUENTA); return }
        val gen = ++abrirCuentaGen
        val id = idDeLaCuenta
        _actionState.value = TableActionState.Working
        viewModelScope.launch {
            val sello = pin.sello()
            val envio = pin.autorizar(LlavesDeMesa.abrirCuenta(id), "tables:update", puedeAbrirCuenta, TextosDeMesaConPin.abrirCuenta(limpio))
            // Cerraron la hoja con el teclado abierto: aunque el gerente haya puesto su PIN, nadie está mirando esa cuenta.
            if (gen != abrirCuentaGen) return@launch
            val token = when (envio) {
                PinAtado.Envio.SinPin -> null
                is PinAtado.Envio.ConPin -> envio.token
                PinAtado.Envio.SinRed -> { _actionState.value = TableActionState.Error(TextosPedidosEnLinea.PIN_SIN_RED); return@launch }
                PinAtado.Envio.NoMandar -> { _actionState.value = TableActionState.Idle; return@launch }
            }
            intentarFicha(gen, vId, CuentaConNombre(limpio, id, token, sello, tipo), comensales, negadas = emptySet(), onReady = {
                hojaDeCuenta.entregar()
                onReady()
            })
        }
    }

    private fun intentarFicha(gen: Long, vId: String, cuenta: CuentaConNombre, comensales: Int, negadas: Set<String>, onReady: () -> Unit) {
        if (gen != abrirCuentaGen) return
        _actionState.value = TableActionState.Working
        fun vigente() = gen == abrirCuentaGen && venueId == vId && !entroOtraSesion(cuenta)
        viewModelScope.launch {
            var entregado = false
            try {
                // Codex r5 #3: la ficha de una apertura en cola cuya cuenta ya se cobró y soltó aquí sí se vuelve a usar (D8: la cuenta
                // nueva sale detrás de su cobro y su «liberar»); si no, se gastaban las fichas abriendo y cobrando de una en una sin red.
                val pendientes = try {
                    syncOutbox.aperturasPendientes(vId)
                        .filterNot { a -> a.localOrderId?.let { repository.cuentaSoltadaSinRed(vId, it) } == true }
                        .mapTo(mutableSetOf()) { it.tableId }
                } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { emptySet() }
                fun elegir() = com.avoqado.pos.tables.domain.elegirFicha(tables.value, negadas + pendientes)
                var ficha = elegir()
                var sinRed = connectivityMonitor?.let { !(it.isConnected.value && it.isServerReachable.value) } == true
                if (ficha == null && !sinRed && vigente()) {
                    val pedido = if (cuenta.autorizacion == null) repository.ensureTabSlots(vId)
                        else repository.ensureTabSlots(vId, cuenta.autorizacion, cuenta.localOrderId, cuenta.sello)
                    if (pedido.isSuccess) { repository.refresh(vId); ficha = elegir() }
                    else if (pedido.exceptionOrNull()?.let(::isNetworkError) == true) sinRed = true
                    else if (vigente()) {
                        entregado = true
                        val error = pedido.exceptionOrNull()!!
                        if (elPinNoSirve(error)) pin.olvidar(LlavesDeMesa.abrirCuenta(cuenta.localOrderId)) // el siguiente toque pide otro
                        _actionState.value = TableActionState.Error(
                            com.avoqado.pos.core.data.network.ServerErrorText.humanize(error, "No se pudo abrir la cuenta"))
                        return@launch
                    }
                }
                // Se cerró la hoja, se eligió otra mesa o entró otra persona mientras se leía la cola o se esperaba al SERVIDOR: no se abre nada.
                if (!vigente()) return@launch
                entregado = true
                if (ficha == null) {
                    _actionState.value = TableActionState.Error(if (sinRed) SIN_FICHAS_SIN_RED else SIN_FICHAS)
                    return@launch
                }
                val elegida = ficha
                _actionState.value = TableActionState.Idle // la apertura de hoy pone su propio `Working` en el mismo instante
                openTableAndStartOrdering(elegida, comensales, cuentaNueva = cuenta, onReady = onReady, siOcupada = {
                    when {
                        gen != abrirCuentaGen -> {}
                        negadas.size + 1 >= MAX_FICHAS_NEGADAS -> _actionState.value = TableActionState.Error(FICHAS_EN_OTRAS_CAJAS)
                        else -> intentarFicha(gen, vId, cuenta, comensales, negadas + elegida.id, onReady)
                    }
                })
            } finally {
                if (!entregado && gen == abrirCuentaGen && _actionState.value is TableActionState.Working) _actionState.value = TableActionState.Idle
            }
        }
    }

    /** El SERVIDOR dijo que ese PIN ya no sirve. Con `peek`, el cuerpo queda sin leer para sacar de él su texto. */
    private fun elPinNoSirve(e: Throwable): Boolean = e is retrofit2.HttpException && e.code() == 403 &&
        e.response()?.errorBody()?.source()?.peek()?.readUtf8()?.let(::codigoDeNegocio) == OnlineOrdersRepository.AUTORIZACION_NO_SIRVE

    /** D8: la apertura va por la cola aunque haya red (la cuenta anterior de la mesa sigue en ella). Cuenta como fallo de red. */
    private class DetrasDeLaCuentaSoltada : java.io.IOException("La cuenta anterior de la mesa sigue en la cola")

    /** Red caída/timeout — nunca un rechazo de negocio del server. */
    private fun isNetworkError(e: Throwable): Boolean = when (e) {
        is java.io.IOException -> true // ConnectException, SocketTimeout, UnknownHost...
        is retrofit2.HttpException -> e.code() in 502..504
        else -> false
    }

    /** Occupied table → ORDERING session over its existing order (add a round). */
    fun startOrdering(table: DiningTable, onReady: () -> Unit) {
        // primaryCheck, NO currentOrder: una mesa con el puntero desincronizado
        // se ve ocupada y debe abrirse igual (ver DiningTable.primaryCheck).
        val order = table.primaryCheck ?: return
        val scopedVenue = venueId ?: return
        val restored = tableSession.abrirDesdePiso(scopedVenue,
            TableSession.Active(
                tableId = table.id,
                tableNumber = table.number,
                areaName = table.areaName,
                orderId = order.id,
                orderNumber = order.orderNumber,
                version = order.version,
                totalCents = round(order.total * 100).toInt(),
                mode = TableSession.Mode.ORDERING,
                isProvisional = order.isProvisional,
                meseroNombre = order.waiterName?.takeIf { it.isNotBlank() },
                esFicha = table.isTabSlot,
                nombreDeCuenta = order.name,
            ),
        ) ?: return
        _selectedTableId.value = null
        onReady()
    }

    /** Multi-cheque: abre la sesión sobre UNA cuenta específica de la mesa. */
    fun startOrderingCheck(table: DiningTable, check: com.avoqado.pos.tables.data.OpenCheckSummary, onReady: () -> Unit) {
        val scopedVenue = venueId ?: return
        val restored = tableSession.abrirDesdePiso(scopedVenue,
            TableSession.Active(
                tableId = table.id,
                tableNumber = table.number,
                areaName = table.areaName,
                orderId = check.id,
                orderNumber = check.orderNumber,
                version = check.version,
                totalCents = round(check.total * 100).toInt(),
                mode = TableSession.Mode.ORDERING,
                isProvisional = check.isProvisional,
                meseroNombre = check.waiterName?.takeIf { it.isNotBlank() },
                esFicha = table.isTabSlot,
                nombreDeCuenta = check.name,
            ),
        ) ?: return
        _selectedTableId.value = null
        onReady()
    }

    /**
     * Occupied table → PAYING session. The Cobrar screen seeds the cart with
     * one "Cuenta Mesa N" line for the order total and the NORMAL payment flow
     * (tip screen, cash/terminal, split) pays the EXISTING order — see the
     * PaymentFlowViewModel seam. On completion the table is released.
     *
     * 🔴 D8 (12-nov, hz:e5ee98bc:D8): hoy NADIE la llama (el plano no tiene «Cobrar»; tocar una mesa ocupada entra a su cuenta, que
     * sí resta los abonos). Si algún día se le pone ese botón: aquí se cobra `order.total` SIN restar abonos. Antes de conectarla,
     * el importe tiene que salir del saldo leído de la cuenta (como `TableOrderViewModel.preparePagar`), o mandar a abrirla. Además,
     * «Cobrar» ya no pone la cuenta de la mesa en su carrito: la regresa a «Mesas» (hz:f240839f:D14).
     */
    fun startCobrar(table: DiningTable, onReady: () -> Unit) {
        val order = table.primaryCheck ?: return
        val vId = venueId ?: return
        if (_actionState.value is TableActionState.Working) return
        viewModelScope.launch {
            _actionState.value = TableActionState.Working
            val epoch = generacion
            val sessionAlSalir = tableSession.current()
            val contextoAlSalir = tableSession.contextoActual()
            val existingForIds = sessionAlSalir?.takeIf { it.orderId == order.id }
            val work = try { syncOutbox.trabajoSinResolverDeLaOrden(vId, existingForIds?.idsDeLaOrden ?: setOf(order.id)) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { null }
            val reason = when {
                tableSession.contextoActual() != contextoAlSalir || venueId != vId || tableSession.current() != sessionAlSalir || generacion != epoch || mutacionesEnVuelo > 0 || cuentaVigente(table) != order.id -> "La cuenta se está actualizando. Intenta en un momento."
                work == null -> "No se pudo revisar si esta mesa tiene cambios sin sincronizar. Intenta de nuevo."
                // D5 · B2b (piloto): con trabajo sin subir o sin red, el saldo sin red se arma en la cuenta (y el plano ya no cobra su
                // total sin restar abonos, A1).
                !order.isProvisional && (work.intents > 0 || connectivityMonitor?.let { !(it.isConnected.value && it.isServerReachable.value) } == true) &&
                    planManager.concedidaPorAvoqado(TableOrderViewModel.CODIGO_PILOTO_SIN_RED) -> ABRE_PARA_COBRAR
                work.intents > 0 -> "Esta mesa tiene cambios sin sincronizar: cóbrala cuando se sincronicen."
                order.isProvisional || tableSession.requiereRevisarSaldo(vId, existingForIds?.idsDeLaOrden ?: setOf(order.id)) -> "Abre esta cuenta para revisar el saldo antes de cobrar."
                else -> null
            }
            if (reason != null) { _actionState.value = TableActionState.Error(reason); return@launch }
            // Mid-split re-entry guard: this table's PAYING session already tracks
            // the live remainder — restarting it from the floor plan must NOT reset
            // the charge target back to the original total (overcharge).
            val existing = tableSession.current()
            if (existing != null && existing.mode == TableSession.Mode.PAYING && existing.orderId == order.id) {
                // El piso conserva el saldo propio, pero no acredita si hubo abonos para separar el cargo.
                // D4 (ronda 2 de Codex): el resumen ES la lectura de esta cuenta; sin mesero ahí, no se conserva el viejo.
                tableSession.start(existing.copy(serviceChargeCents = 0,
                    meseroNombre = order.waiterName?.takeIf { it.isNotBlank() }))
                _selectedTableId.value = null
                _actionState.value = TableActionState.Idle
                onReady()
                return@launch
            }

            tableSession.start(
                TableSession.Active(
                    tableId = table.id,
                    tableNumber = table.number,
                    areaName = table.areaName,
                    orderId = order.id,
                    orderNumber = order.orderNumber,
                    version = order.version,
                    totalCents = round(order.total * 100).toInt(),
                    // Sin cargo: sólo el cheque abierto garantizado conoce sus abonos.
                    mode = TableSession.Mode.PAYING,
                    isProvisional = order.isProvisional,
                    // D4: el «Atendió» del ticket es el mesero dueño de la cuenta, también sin red (resumen del plano).
                    meseroNombre = order.waiterName?.takeIf { it.isNotBlank() },
                    esFicha = table.isTabSlot,
                    nombreDeCuenta = order.name,
                ),
            )
            _selectedTableId.value = null
            _actionState.value = TableActionState.Idle
            onReady()
        }
    }

    /**
     * Split-the-bill: a PARTIAL payment against the table's order — remember
     * the remaining balance as the session's new charge target.
     */
    fun updateTableSessionRemaining(remainingCents: Int) {
        tableSession.updateRemaining(remainingCents)
    }

    /**
     * "Dar de cortesía" (Square's comp): the line stays on the check for the
     * kitchen/audit but stops costing money. Requires a reason; the server
     * rejects it once the order is paid.
     */
    fun compItem(table: DiningTable, itemId: String, reason: String) {
        val order = table.primaryCheck ?: return
        val vId = venueId ?: return
        bloqueoDeSaldo(vId, setOf(order.id))?.let { _actionState.value = TableActionState.Error(it); return }
        viewModelScope.gesto {
            _actionState.value = TableActionState.Working
            motivoParaNoRegalar(vId, order.id)?.let { enSuHoja(table, TableActionState.Error("No se pudo dar de cortesía. $it")); return@gesto }
            mutarCuenta(vId, setOf(order.id)) { repository.compItem(vId, order.id, itemId, reason, table.etiqueta) }.fold(
                onSuccess = {
                    repository.refresh(vId)
                    enSuHoja(table, TableActionState.Success("Producto de cortesía — $reason"))
                },
                onFailure = { e ->
                    errorDelPlano(com.avoqado.pos.core.data.network.ServerErrorText.humanize(e, "No se pudo dar de cortesía"), e, table.id, order.id)
                    viewModelScope.launch { repository.refresh(vId) } // aparte: con la hoja cerrada, el aviso se dice al acabar este toque
                },
            )
        }
    }

    /**
     * "Anular cuenta" (Square's void-check): cancels the table's open order
     * with the mandatory reason; the server releases the table. Rejected
     * server-side if the order is PAID or a terminal charge is in flight.
     */
    fun anularCuenta(foto: DiningTable, reason: String) {
        val elegida = foto.primaryCheck ?: return
        val vId = venueId ?: return
        bloqueoDeSaldo(vId, setOf(elegida.id))?.let { _actionState.value = TableActionState.Error(it); return }
        val sessionEpoch = tableSession.contextoActual()
        val quien = quienToca()
        viewModelScope.gesto {
            _actionState.value = TableActionState.Working
            // Ola 5 (r9 #1): [foto] es la mesa como se veía al ABRIR el diálogo; se anula ESA cuenta (con su id de ahora), nunca la principal
            // que tenga la mesa al confirmar (otra caja pudo cobrarla y abrir otra).
            val table = conIdVigente(vId, foto)
            val order = table.primaryCheck ?: return@gesto
            if (!sigueEnSuLugar(foto, order.id, elegida.id)) {
                repository.refresh(vId)
                errorDelPlano(CUENTA_CAMBIO_DE_LUGAR, mesa = foto.id, cuenta = elegida.id)
                return@gesto
            }
            motivoParaNoCancelar(vId, order.id)?.let { errorDelPlano(it, mesa = foto.id, cuenta = elegida.id); return@gesto }
            val cuentas = cuentasDeLaMesa(table)
            // Ola 4: el SERVIDOR anula sólo si la cuenta sigue en esta mesa o ficha (si no, 409 `ORDER_MOVED`).
            // Ola 8 (r12 #1): ya no se libera la mesa aparte: el SERVIDOR la libera en la misma transacción de la anulación (con sólo la
            // mesa, una liberación suelta podía pasar a libre una mesa que otra caja reservó). El plano se refresca y la muestra libre.
            mutarCuenta(vId, setOf(order.id), quien = quien) { repository.cancelOrder(vId, order.id, reason, com.avoqado.pos.tables.data.EsperadoDeAnular(table.id)) }.fold(
                onSuccess = { aplicado ->
                    refrescarTrasLote(vId, if (aplicado == com.avoqado.pos.tables.data.Aplicado.AHORA) 0 else 1)
                    // The cancelled order must never keep steering a session.
                    tableSession.finalizar(vId, setOf(order.id), sessionEpoch)
                    lanHub.release(table.id)
                    // hz:dcc82294:D6: si mientras tanto abrió la hoja de otra cuenta, ésa se queda.
                    if (soltarLaHoja(foto.id, elegida.id)) _selectedTableId.value = null
                    // Ola 8 (r12 #3): sólo un 2xx es «anulada»; lo encolado se aplicará al sincronizar (si se rechaza, a la cuarentena).
                    // H65: la hoja ya se cerró: el resultado lo dice el plano.
                    if (aplicado == com.avoqado.pos.tables.data.Aplicado.AHORA) {
                        showMessage(com.avoqado.pos.tables.domain.avisoDeCuentaCancelada(table.etiqueta, cuentas, setOf(order.id, elegida.id)))
                    } else {
                        showAviso(com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR)
                    }
                },
                onFailure = { e ->
                    repository.refresh(vId)
                    // Un cobro con tarjeta vivo tiene texto propio: dice QUÉ hacer (cancelarlo o
                    // esperar), no sólo qué pasó.
                    errorDelPlano(
                        com.avoqado.pos.core.data.network.ServerErrorText.humanizeCancelacionDeCuenta(e, "No se pudo cancelar la cuenta"), e, foto.id, elegida.id,
                    )
                },
            )
        }
    }

    fun exitTableMode() {
        val current = tableSession.current()
        val tableId = current?.tableId
        val scopedVenue = venueId
        if (current != null && scopedVenue != null) tableSession.estacionar(scopedVenue, current)
        // Salir del panel sin cobrar NO debe dejar la mesa retenida: se suelta
        // ya, en vez de hacer esperar 30s al TTL. La cuenta sigue abierta en el
        // server; lo que se libera es el permiso de edición en la LAN.
        if (tableId != null) viewModelScope.launch { lanHub.release(tableId) }
    }

    // MARK: - After payment (called from the Checkout completion in PAYING mode)

    /**
     * Releases the table once its order was fully paid through the normal flow.
     *
     * @param cobroEnCola D24 (12-nov): el cobro quedó en la cola de COBROS (`pending_payments`) y todavía no sube. Pedir «liberar
     *   mesa» ahora llega al servidor ANTES que su pago (`CLEAR_TABLE` por la otra cola, o `/clear` en línea si la red volvió) y
     *   sale rechazado: una «operación por revisar» falsa. La mesa la libera el SERVIDOR al saldarse su última cuenta
     *   (`releaseTableIfSettled`); si ese cobro no la salda, sigue ocupada con su saldo. Aquí sólo se cierra la sesión del aparato.
     *   ponytail: sin segundo intento desde el aparato si al SERVIDOR le falla esa liberación (pasajero; Codex r1 #1). No toca
     *   dinero y el plano pinta libre una mesa sin cuenta viva ([DiningTable.isAvailable]). Si duele: que el SERVIDOR reintente.
     */
    fun finishTableAfterPayment(cobroEnCola: Boolean = false) {
        val session = tableSession.current() ?: return
        val vId = venueId ?: return
        bloqueoDeSaldo(vId, session.idsDeLaOrden)?.let { _actionState.value = TableActionState.Error(it); return }
        val sessionEpoch = tableSession.contextoActual()
        viewModelScope.launch {
            // Server-driven settle check: clearTable succeeds ONLY when the
            // order is fully PAID. If it's still PARTIAL (split-the-bill),
            // keep the session alive so the next payment stays routed to it.
            // D87: «liberar» también se rechaza cuando ESTA cuenta ya se pagó y OTRA de la mesa (cuenta aparte) todavía debe: se le
            // pregunta al SERVIDOR por la cuenta misma. Sin red el clear ya se encoló y pasó (D75), así que esto sólo corre con red.
            // ponytail: si el rechazo llega y esa lectura falla, la sesión sigue en PAYING hasta reabrir la mesa (como antes de D87).
            // D8 (hz:033d44ca:D8): sin red, la mesa se suelta en ESTE plano si todo su dinero va por la cola de mesas, detrás de su
            // «liberar» (nada en la cola de COBROS, D62): así se le puede abrir otra cuenta, que sale después por la misma cola.
            val cleared = cobroEnCola || pagoEnCaminoSinPermiso(vId, session.idsDeLaOrden) || mutarCuenta(vId, session.idsDeLaOrden) {
                repository.clearTable(vId, session.tableId, session.orderId).also { liberada ->
                    if (liberada.isSuccess) repository.soltarTrasCobroSinRed(vId, session.tableId, session.orderId, session.idsDeLaOrden) {
                        todoPorLaColaDeMesas(vId, session.orderId)
                    }
                }
            }.isSuccess ||
                repository.cuentaCobradaEnServidor(vId, session.orderId)
            // D8 (Codex r2 #5): la sesión se cierra ANTES del refresco. Sin red el GET puede tardar (WiFi sin internet) y «Venta nueva»
            // cancela esta corrutina: la sesión cobrada quedaba en PAYING y «Cobrar» la volvía a ofrecer, con la mesa ya libre.
            if (cleared) {
                tableSession.finalizar(vId, session.idsDeLaOrden, sessionEpoch)
                // 🛰️ Soltar el lease: si no, la mesa queda "de este mesero"
                // hasta que caduque el TTL y nadie más la puede abrir en 30s.
                lanHub.release(session.tableId)
            }
            repository.refresh(vId)
        }
    }

    /**
     * Permisos 4e-5 (hz:1c2e2347:D7, Codex r1 #8): sin permiso para liberar, `clearTable` pregunta si la cuenta ya se cobró. Si algo de
     * esta cuenta sigue en la cola de mesas (lo normal: se abrió sin red y falta subir su efectivo; `trabajoEnCamino` cuenta cualquier
     * trabajo suyo, no sólo el cobro), el SERVIDOR (la red ya volvió) contesta que debe y la sesión se quedaba en PAYING: se cierra sin
     * preguntar y él suelta la mesa al recibir el pago. Aquí sólo se llega con la cuenta cobrada completa. Sin poder leer la cola, se pregunta.
     */
    private suspend fun pagoEnCaminoSinPermiso(vId: String, ids: Set<String>): Boolean = !roleManager.canUpdateTables &&
        try { syncOutbox.trabajoEnCamino(vId, ids) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { false }

    /** D8: ¿ningún cobro de esta cuenta quedó en la cola de COBROS (D62)? Sin poder leerlo, no (la mesa se queda como hoy). */
    private suspend fun todoPorLaColaDeMesas(vId: String, orderId: String): Boolean =
        efectivoDeLaCuentaEnColaDeCobros(efectivoEnColaDeCobros, draftStore, tableSession, vId, orderId, discoParaFusionar) ==
            com.avoqado.pos.payment.data.EfectivoDelPedido.NINGUNO

    // MARK: - Acciones masivas del plano («Seleccionar cuentas»)

    /**
     * hz:95925cb6:D16: lo que dice el plano mientras corre un lote (null = ninguno). Con el SERVIDOR colgado la primera cuenta espera su
     * plazo (10 s) y el plano se veía normal: el mesero repetía la acción. Mientras haya uno, los botones de lote se apagan.
     */
    private val _loteEnCurso = MutableStateFlow<String?>(null)
    val loteEnCurso: StateFlow<String?> = _loteEnCurso.asStateFlow()

    /** Un lote a la vez. [lote] llama a su parámetro con la posición (desde 1) y el total antes de cada cuenta. */
    private fun correrLote(lote: suspend (paso: (Int, Int) -> Unit) -> Unit) {
        if (_loteEnCurso.value != null) return
        _loteEnCurso.value = textoDeLoteEnCurso(1, 1)
        val quien = quienToca()
        val vId = venueId
        viewModelScope.gesto {
            try {
                lote { i, total -> _loteEnCurso.value = textoDeLoteEnCurso(i, total) }
                if (quienToca() != quien) pasarResumenAQuienEsta(vId)
            } finally { _loteEnCurso.value = null }
        }
    }

    /**
     * hz:dcc82294:D6 (visto en la tablet): al entrar otra persona toda la pantalla se rehace y el lote termina en ésta, que ya nadie ve. Lo que
     * no se hizo se deja para la que está; los motivos que decide este aparato («Entró otra persona…») no tienen otro aviso.
     */
    private fun pasarResumenAQuienEsta(vId: String?) {
        val resumen = _actionMessage.value?.takeIf { _actionIsError.value } ?: return
        val completo = listOfNotNull(resumen, _actionHint.value).joinToString("\n")
        lector.seDice(emptySet())
        _actionMessage.value = null
        tableSession.avisos.dejar(com.avoqado.pos.tables.data.AvisosDeMesa.Aviso(completo, com.avoqado.pos.tables.data.AvisosDeMesa.Tipo.RECHAZO, vId))
    }

    /**
     * Por qué fallaron las cuentas de un lote. Con un solo motivo, ése; con varios, todos y de qué mesas es cada uno: sólo se decía el primero,
     * y el de las demás no se leía en ningún lado (hz:dcc82294:D6).
     */
    private class Motivos {
        private val mesas = linkedMapOf<String, MutableSet<String>>()
        private var conMesa = false
        /** [siempreConMesa]: aunque sea el único, dice de qué mesa es. */
        fun falla(mesa: String, motivo: String, siempreConMesa: Boolean = false) {
            mesas.getOrPut(motivo) { linkedSetOf() } += mesa
            conMesa = conMesa || siempreConMesa || motivo == com.avoqado.pos.tables.domain.ENTRO_OTRA_PERSONA
        }
        val texto: String?
            get() = mesas.entries.joinToString("\n") { (motivo, de) -> if (conMesa || mesas.size > 1) "${de.joinToString(", ")}: $motivo" else motivo }
                .ifEmpty { null }
    }

    /** El plano tras un lote. Si algo quedó en la cola, quizá nadie contesta: el aviso no espera otros 30 s a que se relea. */
    private suspend fun refrescarTrasLote(vId: String, enCola: Int) {
        if (enCola > 0) viewModelScope.launch { repository.refresh(vId) } else repository.refresh(vId)
    }

    /**
     * Codex r5 (antes de unir) y r8 #1: el diálogo de «Unir» o «Anular» guarda su foto al abrirse; si mientras tanto llegó el acuse de una
     * apertura sin red, su id local ya es el del SERVIDOR. La petición va con el id de AHORA (mapeo del borrador), en fichas y en mesas.
     */
    private suspend fun conIdVigente(vId: String, table: DiningTable): DiningTable {
        val provisionales = table.openOrders.filter { it.isProvisional }
        if (provisionales.isEmpty()) return table
        val reales = kotlinx.coroutines.withContext(discoParaFusionar) {
            provisionales.associate { c -> c.id to repository.idVigente(vId, c.id).takeIf { it.isNotBlank() && it != c.id } }
        }.filterValues { it != null }
        if (reales.isEmpty()) return table
        return table.copy(
            openOrders = table.openOrders.map { c -> reales[c.id]?.let { c.copy(id = it, isProvisional = false) } ?: c },
            currentOrder = table.currentOrder?.let { o -> reales[o.id]?.let { o.copy(id = it) } ?: o },
        )
    }

    /**
     * Codex r6 R4 y r7: ¿la cuenta sigue VIVA en la mesa o ficha que tenía en la foto ([foto])? Se revisa justo antes de SU petición, por
     * el id de la foto y el de ahora. Es un atajo: el juez es el SERVIDOR (Ola 4, `esperado` y su 409 `ORDER_MOVED`).
     */
    private fun sigueEnSuLugar(foto: DiningTable, vararg ids: String?): Boolean {
        val buscados = ids.filterNotNull().toSet()
        val mesa = repository.tables.value.firstOrNull { it.id == foto.id } ?: return false
        return mesa.openOrders.any { it.id in buscados } || mesa.currentOrder?.id in buscados
    }

    /** Todas las cuentas de la mesa, como las ve este aparato: [table] puede ser una foto con una sola. */
    private fun cuentasDeLaMesa(table: DiningTable) = repository.tables.value.firstOrNull { it.id == table.id }?.openOrders.orEmpty()

    /** H59: lo mismo que pone en gris «Cancelar cuenta» dentro de la cuenta (H57). */
    private suspend fun motivoParaNoCancelar(vId: String, orderId: String): String? = motivoParaNoCancelar(loSuyoEnLasColas(vId, orderId))

    private suspend fun motivoParaNoRegalar(vId: String, orderId: String): String? =
        motivoParaNoRegalar(loSuyoEnLasColas(vId, orderId, sinLeerLosCobros = null))

    /**
     * Lo que las dos colas guardan de la cuenta, como lo lee ella por dentro. Si una no se puede leer, no frena: decide el SERVIDOR. Con
     * [sinLeerLosCobros] null (D14, la cortesía), una cola de COBROS ilegible contesta null, igual que la otra.
     */
    private suspend fun loSuyoEnLasColas(vId: String, orderId: String, sinLeerLosCobros: com.avoqado.pos.payment.data.EfectivoDelPedido? =
        com.avoqado.pos.payment.data.EfectivoDelPedido.NINGUNO): EnLasColas? = try {
        (efectivoDeLaCuentaEnColaDeCobros(efectivoEnColaDeCobros, draftStore, tableSession, vId, orderId, discoParaFusionar) ?: sinLeerLosCobros)
            ?.let { EnLasColas(syncOutbox.filasSinResolverDeLaOrden(vId, repository.llavesEnLaCola(vId, orderId)), it) }
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }

    /** Anula la cuenta de CADA mesa seleccionada (ocupadas) con una razón: la de la foto del diálogo, nunca otra (r7). */
    fun bulkAnular(seleccion: List<DiningTable>, reason: String,
        /** Ola 8: cuántas quedaron en la cola (se aplicarán al sincronizar); [onDone] cuenta en `ok` sólo las que el SERVIDOR ya hizo. */
        alEncolar: (Int) -> Unit = {},
        /** hz:a3cf9914:D28: la primera que se mandó con el PIN y perdió la respuesta (no cuenta en `fail`); se entrega antes de [onDone]. */
        alNoConfirmar: (Throwable) -> Unit = {},
        onDone: (Int, Int, String?) -> Unit) {
        val vId = venueId ?: return
        val sessionEpoch = tableSession.contextoActual()
        val quien = quienToca()
        correrLote { paso ->
            var ok = 0
            var fail = 0
            // El MOTIVO: "3 anuladas, 1 falló" sin decir por qué deja al mesero sin su siguiente movimiento, y el más probable es un cobro vivo.
            val motivos = Motivos()
            var enCola = 0
            var sinConfirmar: Throwable? = null
            seleccion.forEachIndexed { i, foto ->
                paso(i + 1, seleccion.size)
                val table = conIdVigente(vId, foto)
                val order = table.primaryCheck ?: return@forEachIndexed
                val etiqueta = etiquetaDeCuenta(table.etiqueta, cuentasDeLaMesa(table), setOf(order.id))
                // r7: justo antes de su petición; si cambió de lugar no se anula ni se libera su mesa de origen.
                if (!sigueEnSuLugar(foto, order.id, foto.primaryCheck?.id)) {
                    motivos.falla(etiqueta, CUENTA_CAMBIO_DE_LUGAR); fail++; return@forEachIndexed
                }
                bloqueoDeSaldo(vId, setOf(order.id))?.let { motivos.falla(etiqueta, it); fail++; return@forEachIndexed }
                motivoParaNoCancelar(vId, order.id)?.let {
                    motivos.falla(etiqueta, it, siempreConMesa = true)
                    fail++; return@forEachIndexed
                }
                // Ola 4: el SERVIDOR anula sólo si la cuenta sigue en esa mesa o ficha (si no, 409 `ORDER_MOVED` y se sigue con las demás).
                val esperado = com.avoqado.pos.tables.data.EsperadoDeAnular(foto.id)
                // Ola 8 (r12 #1): sin liberar la mesa aparte (el SERVIDOR la libera al anular; ver [anularCuenta]).
                mutarCuenta(vId, setOf(order.id), quien = quien) { repository.cancelOrder(vId, order.id, reason, esperado) }.fold(
                    onSuccess = { aplicado ->
                        tableSession.finalizar(vId, setOf(order.id), sessionEpoch)
                        lanHub.release(table.id)
                        if (aplicado == com.avoqado.pos.tables.data.Aplicado.AHORA) ok++ else enCola++
                    },
                    onFailure = { e ->
                        // D28: la que se mandó con el PIN y perdió la respuesta no es fallida (no se sabe): se avisa aparte.
                        if (e.sinConfirmarTrasAutorizar()) { if (sinConfirmar == null) sinConfirmar = e; return@fold }
                        fail++
                        motivos.falla(etiqueta, com.avoqado.pos.core.data.network.ServerErrorText
                            .humanizeCancelacionDeCuenta(e, "No se pudo cancelar la cuenta"))
                    },
                )
            }
            refrescarTrasLote(vId, enCola)
            alEncolar(enCola)
            sinConfirmar?.let(alNoConfirmar)
            onDone(ok, fail, motivos.texto)
        }
    }

    /** Asigna las cuentas de las mesas seleccionadas a otro mesero. D24: [alEncolar] cuenta las que quedaron en la cola sin red; `ok` sólo las que el SERVIDOR ya hizo. */
    fun bulkAsignar(seleccion: List<DiningTable>, staffId: String, alEncolar: (Int) -> Unit = {},
        /** hz:a3cf9914:D28: como en [bulkAnular]. */
        alNoConfirmar: (Throwable) -> Unit = {}, onDone: (Int, Int, String?) -> Unit) {
        val quien = quienToca()
        loteSobreSuCuenta(seleccion, "No se pudo asignar", alEncolar, alNoConfirmar, onDone) { vId, orderId ->
            mutarCuenta(vId, setOf(orderId), revisarSaldo = false, quien = quien) { repository.assignOrder(vId, orderId, staffId) }
        }
    }

    /**
     * Cortesía de la cuenta COMPLETA de cada mesa seleccionada. hz:95925cb6:D2: [alEncolar] como en [bulkAsignar]. D14: la que tiene efectivo
     * por subir no se regala y cuenta como fallida; las demás siguen.
     */
    fun bulkCortesia(seleccion: List<DiningTable>, reason: String, alEncolar: (Int) -> Unit = {},
        /** hz:a3cf9914:D28: como en [bulkAnular]. */
        alNoConfirmar: (Throwable) -> Unit = {}, onDone: (Int, Int, String?) -> Unit) {
        val quien = quienToca()
        loteSobreSuCuenta(seleccion, "No se pudo dar de cortesía", alEncolar, alNoConfirmar, onDone,
            frena = { vId, orderId -> bloqueoDeSaldo(vId, setOf(orderId)) ?: motivoParaNoRegalar(vId, orderId) }) { vId, orderId ->
            mutarCuenta(vId, setOf(orderId), quien = quien) { repository.compWholeOrder(vId, orderId, reason) }
        }
    }

    /**
     * H74: «Cortesía» y «Asignar», una por una y como [bulkAnular]: sobre la cuenta que decía la ventana ([seleccion] es su foto), nunca la que
     * haya quedado primero. [frena] = por qué ésta no se manda. [onDone] trae el motivo de la primera que falló; [siFalla], si nadie lo dice.
     */
    private fun loteSobreSuCuenta(seleccion: List<DiningTable>, siFalla: String, alEncolar: (Int) -> Unit, alNoConfirmar: (Throwable) -> Unit,
        onDone: (Int, Int, String?) -> Unit, frena: suspend (String, String) -> String? = { _, _ -> null },
        aplicar: suspend (String, String) -> Result<com.avoqado.pos.tables.data.Aplicado>) {
        val vId = venueId ?: return
        correrLote { paso ->
            var ok = 0
            var fail = 0
            var enCola = 0
            val motivos = Motivos()
            var sinConfirmar: Throwable? = null
            seleccion.forEachIndexed { i, foto ->
                paso(i + 1, seleccion.size)
                val table = conIdVigente(vId, foto)
                val order = table.primaryCheck ?: return@forEachIndexed
                val etiqueta = etiquetaDeCuenta(table.etiqueta, cuentasDeLaMesa(table), setOf(order.id))
                if (!sigueEnSuLugar(foto, order.id, foto.primaryCheck?.id)) {
                    motivos.falla(etiqueta, CUENTA_CAMBIO_DE_LUGAR); fail++; return@forEachIndexed
                }
                frena(vId, order.id)?.let {
                    motivos.falla(etiqueta, it, siempreConMesa = true)
                    fail++; return@forEachIndexed
                }
                aplicar(vId, order.id).fold(
                    onSuccess = { aplicado -> if (aplicado == com.avoqado.pos.tables.data.Aplicado.AHORA) ok++ else enCola++ },
                    onFailure = { e ->
                        if (e.sinConfirmarTrasAutorizar()) { if (sinConfirmar == null) sinConfirmar = e; return@fold }
                        fail++
                        motivos.falla(etiqueta, com.avoqado.pos.core.data.network.ServerErrorText.humanize(e, siFalla))
                    },
                )
            }
            refrescarTrasLote(vId, enCola)
            alEncolar(enCola)
            sinConfirmar?.let(alNoConfirmar)
            onDone(ok, fail, motivos.texto)
        }
    }

    /** Mueve la cuenta de UNA mesa seleccionada a una mesa libre: la de la foto de la ventana, nunca otra (H74). */
    fun bulkMover(foto: DiningTable, targetTableId: String,
        /** hz:a3cf9914:D28: se mandó con el PIN y perdió la respuesta; se entrega antes de su `onDone(false, …)`. */
        alNoConfirmar: (Throwable) -> Unit = {}, onDone: (Boolean, String) -> Unit) {
        val vId = venueId ?: return
        val elegida = foto.primaryCheck ?: return
        val sessionEpoch = tableSession.contextoActual()
        val quien = quienToca()
        correrLote {
            val order = conIdVigente(vId, foto).primaryCheck ?: return@correrLote
            if (!sigueEnSuLugar(foto, order.id, elegida.id)) { onDone(false, CUENTA_CAMBIO_DE_LUGAR); return@correrLote }
            mutarCuenta(vId, setOf(order.id), revisarSaldo = false, quien = quien) { repository.moveOrder(vId, order.id, targetTableId) }.fold(
                onSuccess = { aplicado ->
                    tableSession.finalizar(vId, setOf(order.id), sessionEpoch)
                    refrescarTrasLote(vId, if (aplicado == com.avoqado.pos.tables.data.Aplicado.AHORA) 0 else 1)
                    // D19: sólo un 2xx es «movida»; sin red quedó en la cola.
                    onDone(true, if (aplicado == com.avoqado.pos.tables.data.Aplicado.AHORA) "Cuenta movida"
                        else com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR)
                },
                onFailure = { e ->
                    if (e.sinConfirmarTrasAutorizar()) alNoConfirmar(e)
                    onDone(false, com.avoqado.pos.core.data.network.ServerErrorText.humanize(e, "No se pudo mover"))
                },
            )
        }
    }

    /**
     * "Unir mesas": vuelca las cuentas de las otras mesas seleccionadas en la
     * de [target], y el server cierra las de origen. Sirve para el caso real de
     * dos mesas que se juntan y piden una sola cuenta.
     *
     * 🔴 Secuencial y no en paralelo A PROPÓSITO: el server revalida dentro de
     * la transacción y rechaza fusiones cruzadas concurrentes. En paralelo, dos
     * merges sobre la misma cuenta destino se pisarían y una fallaría con
     * "la cuenta cambió mientras se fusionaba".
     *
     * Se informa cuántas entraron y cuántas no: si una falla (p. ej. traía un
     * descuento), las demás YA se fusionaron y decir solo "no se pudo" seria
     * mentira sobre el estado de las cuentas.
     */
    fun bulkUnir(destino: DiningTable, origenes: List<DiningTable>,
        /** Ola 8: cuántas uniones quedaron en la cola; [onDone] cuenta en `ok` sólo las que el SERVIDOR ya hizo. */
        alEncolar: (Int) -> Unit = {},
        /** hz:a3cf9914:D28: como en [bulkAnular]; las sin confirmar nunca cuentan como fallidas, tampoco en la salida anticipada. */
        alNoConfirmar: (Throwable) -> Unit = {},
        onDone: (Int, Int, String?) -> Unit) {
        val vId = venueId ?: return
        if (destino.primaryCheck == null) return
        val sessionEpoch = tableSession.contextoActual()
        val quien = quienToca()
        correrLote { paso ->
            val target = conIdVigente(vId, destino)
            val pares = origenes.map { it to conIdVigente(vId, it) }
            val sources = pares.map { it.second }
            val targetOrder = target.primaryCheck ?: return@correrLote
            // r7: de qué mesa o ficha de la foto es cada cuenta, y con qué id estaba ahí (se revisa justo antes de su fusión).
            val fotoDe = (pares + (destino to target)).flatMap { (foto, alDia) ->
                openOrderIds(alDia).zip(openOrderIds(foto)).map { (ahora, enLaFoto) -> ahora to (foto to enLaFoto) }
            }.toMap()
            fun sigue(id: String) = fotoDe[id]?.let { (foto, enLaFoto) -> sigueEnSuLugar(foto, id, enLaFoto) } == true
            var ok = 0
            var fail = 0
            var enCola = 0
            val motivos = Motivos()
            fun etiqueta(id: String) = fotoDe[id]?.first?.etiqueta.orEmpty()
            // D28: las que se mandaron con el PIN y perdieron la respuesta: no son fallidas (no se sabe), se avisan aparte.
            var sinConfirmar = 0
            var primeraSinConfirmar: Throwable? = null
            // 🔴 TODAS las cuentas abiertas, no solo la "actual" de cada mesa.
            // Unir el cheque actual dejaba la mesa origen OCUPADA con sus otros
            // cheques —el server la re-apunta a una cuenta hermana— y entonces
            // "unir mesas" no unía nada visible. Se incluyen también las
            // hermanas del DESTINO para que quede UNA sola cuenta.
            val todas = (sources + target)
                .flatMap { openOrderIds(it) }
                .distinct()
                .filter { it != targetOrder.id }
            // r8 #2: primero dónde está cada cuenta: la que ya cambió de lugar se excluye (sin frenar a las demás) ANTES de revisar efectivo.
            // Si el destino cambió de lugar, no se une nada.
            if (!sigue(targetOrder.id)) { onDone(0, todas.size, CUENTA_CAMBIO_DE_LUGAR); return@correrLote }
            val (orderIds, movidas) = todas.partition { sigue(it) }
            fail = movidas.size
            movidas.forEach { motivos.falla(etiqueta(it), CUENTA_CAMBIO_DE_LUGAR) }
            // D62: antes de unir NADA, ninguna cuenta que se junta puede tener efectivo en la cola de COBROS (en cola, por revisar o sin
            // poder leerla): su fila se queda con la llave de esa cuenta y la mesa destino ofrecería su total. Si una ya tiene abono, no
            // se une ninguna (no queda una unión a medias por algo que ya se sabía). H73: tampoco con efectivo por subir en la que recibe.
            suspend fun motivoParaNoUnir(sourceOrderId: String): Pair<String, String>? = // la cuenta que lo impide y por qué
                motivoParaFusionar(efectivoDeLaCuentaEnColaDeCobros(efectivoEnColaDeCobros, draftStore, tableSession, vId, sourceOrderId,
                    discoParaFusionar))?.let { sourceOrderId to it }
                    ?: motivoParaNoRecibirOtra(loSuyoEnLasColas(vId, targetOrder.id))?.let { targetOrder.id to it }
            for (sourceOrderId in orderIds) motivoParaNoUnir(sourceOrderId)?.let { (_, motivo) -> onDone(0, todas.size, motivo); return@correrLote }
            for ((i, sourceOrderId) in orderIds.withIndex()) {
                paso(i + 1, orderIds.size)
                // r7 (Codex r6 R4): el destino y esta cuenta siguen vivos donde estaban en la foto; si no, ésta no se une.
                val movida = listOf(targetOrder.id, sourceOrderId).firstOrNull { !sigue(it) }
                if (movida != null) {
                    fail++
                    motivos.falla(etiqueta(movida), CUENTA_CAMBIO_DE_LUGAR)
                    continue
                }
                // D62 (Codex r3 #1): las fusiones van una por una y pueden tardar; mientras, la cajera puede abrir otra cuenta de la lista
                // y abonarle. Cada cuenta se vuelve a revisar justo antes de SU fusión; si ya tiene un abono, se para ahí y se dice
                // cuántas sí entraron (nunca se junta una cuenta con efectivo sin subir).
                motivoParaNoUnir(sourceOrderId)?.let { (cual, motivo) ->
                    fail = todas.size - ok - enCola - sinConfirmar
                    motivos.falla(etiqueta(cual), motivo)
                    refrescarTrasLote(vId, enCola)
                    alEncolar(enCola)
                    primeraSinConfirmar?.let(alNoConfirmar)
                    onDone(ok, fail, motivos.texto)
                    return@correrLote
                }
                // Ola 4: el SERVIDOR une sólo si el destino y el origen siguen donde estaban en la foto (si no, 409 `ORDER_MOVED`).
                val esperado = com.avoqado.pos.tables.data.EsperadoDeUnir(
                    destino = com.avoqado.pos.tables.data.EsperadoDeAnular(destino.id),
                    origenes = listOf(com.avoqado.pos.tables.data.OrigenEsperado(sourceOrderId, fotoDe[sourceOrderId]?.first?.id)),
                )
                mutarCuenta(vId, setOf(targetOrder.id, sourceOrderId), quien = quien) {
                    repository.mergeOrders(vId, targetOrder.id, sourceOrderId, esperado)
                }.fold(
                    onSuccess = { aplicado ->
                        tableSession.finalizar(vId, setOf(sourceOrderId), sessionEpoch)
                        tableSession.marcarSaldoDesconocido(vId, setOf(targetOrder.id), sessionEpoch)
                        if (aplicado == com.avoqado.pos.tables.data.Aplicado.AHORA) ok++ else enCola++
                    },
                    onFailure = { e ->
                        if (e.sinConfirmarTrasAutorizar()) {
                            sinConfirmar++
                            if (primeraSinConfirmar == null) primeraSinConfirmar = e
                            return@fold
                        }
                        fail++
                        motivos.falla(etiqueta(sourceOrderId), com.avoqado.pos.core.data.network.ServerErrorText
                            .humanizeCancelacionDeCuenta(e, "No se pudo fusionar"))
                    },
                )
            }
            refrescarTrasLote(vId, enCola)
            alEncolar(enCola)
            primeraSinConfirmar?.let(alNoConfirmar)
            onDone(ok, fail, motivos.texto)
        }
    }

    /** Cuentas abiertas de la mesa; cae a la actual si el server no mandó la lista. */
    private fun openOrderIds(table: DiningTable): List<String> =
        if (table.openOrders.isNotEmpty()) table.openOrders.map { it.id }
        else listOfNotNull(table.primaryCheck?.id)

    // MARK: - Saldo de la hoja (D25)

    private val _saldoDeLaHoja = MutableStateFlow<SaldoDeLaHoja?>(null)
    /** Lo que la hoja de la mesa sabe de lo ya pagado ([textoCobrarCuenta]). */
    val saldoDeLaHoja: StateFlow<SaldoDeLaHoja?> = _saldoDeLaHoja.asStateFlow()
    private var lecturaDeLaHoja: Job? = null

    /**
     * D25 (Flautas, 20-nov): con un abono de $10, la hoja decía «Cobrar cuenta • $60.00» y la cuenta «Por pagar $50.00». El plano no
     * trae pagos, así que la hoja lee la cuenta del servidor y la convierte con [saldoDelCheque], lo mismo que la cuenta. Y con la
     * MISMA condición: la cuenta de una mesa del servidor sólo da un número con una lectura al día (si no, «Saldo por confirmar» y
     * «Pagar» sin importe), así que la hoja sólo lo da con SU lectura al día y confirmada. Sin red, leyendo o sin confirmar: sin
     * importe (QA en la SAMSUNG, 21-nov: la hoja prometía $50 con lo guardado y la cuenta decía «Saldo por confirmar»). Sólo cambia
     * el texto: el botón sigue abriendo la cuenta, cuyo «Pagar» cobra lo que falta.
     */
    fun leerSaldoDeLaHoja(table: DiningTable) {
        lecturaDeLaHoja?.cancel()
        _saldoDeLaHoja.value = null
        val check = table.primaryCheck?.takeIf { !it.isProvisional } ?: return
        val vId = venueId ?: return
        val totalCents = round(check.total * 100).toInt()
        lecturaDeLaHoja = viewModelScope.launch {
            val saldo = repository.getOrderDetail(vId, check.id).getOrNull()?.takeIf { it.id == check.id }?.let(::saldoDelCheque)
                ?.takeIf { it.confirmado } ?: return@launch
            if (venueId == vId) _saldoDeLaHoja.value = SaldoDeLaHoja(check.id, totalCents, saldo.pagadoCents, saldo.porPagarCents)
        }
    }

    // MARK: - Pre-bill

    /** Prints the precuenta (items + total, no payment info) on the RECEIPT printer. */
    fun printPreBill(table: DiningTable) {
        val printer = printerService.getDefaultPrinter(PrinterRole.RECEIPT) ?: run {
            _actionState.value = TableActionState.Error("No hay impresora de tickets en esta caja. Agrégala en Más › Impresoras y cajón.")
            return
        }
        viewModelScope.launch {
            _actionState.value = TableActionState.Working
            val order = prepararPreCuenta(table) ?: return@launch
            try {
                fun cents(v: Double) = round(v * 100).toInt()
                val subtotal = cents(order.subtotal)
                val balance = order.preBillBalance
                val receipt = ReceiptData(
                    orderNumber = order.orderNumber,
                    orderType = "${table.etiqueta} - PRECUENTA",
                    items = renglonesDelPapel(order),
                    subtotal = subtotal,
                    taxAmount = cents(order.addedTaxAmount),
                    discountAmount = cents(order.discountAmount).coerceIn(0, subtotal.coerceAtLeast(0)).takeIf { it > 0 },
                    discounts = com.avoqado.pos.printing.data.model.descuentosDelTicket(order),
                    total = balance?.orderTotalCents ?: cents(order.total),
                    tipAmount = balance?.tipAmountCents?.takeIf { it > 0 },
                    serviceChargeAmount = cents(order.serviceChargeAmount).takeIf { it > 0 },
                    venueName = secureStorage.venueName ?: "Avoqado",
                    cashierName = order.waiter?.name,
                    isPreBill = true,
                    paidAmount = balance?.totalPaidCents,
                    remainingAmount = balance?.remainingBalanceCents,
                )
                printerService.printReceipt(receipt, printer)
                enSuHoja(table, TableActionState.Success("Precuenta impresa"))
            } catch (e: Exception) {
                enSuHoja(table, TableActionState.Error("No se pudo imprimir: ${com.avoqado.pos.core.data.network.ServerErrorText.humanize(e, "desconocido")}"))
            }
        }
    }

    /**
     * Propiedad de mesa: el server responde 403 TABLE_OWNED_BY_OTHER con un
     * mensaje ya humano ("Solo Juan Pérez puede modificar esta mesa") — úsalo
     * tal cual en vez del texto genérico de HttpException.
     */
    private fun friendlyTableError(e: Throwable, fallback: String): String {
        val http = e as? retrofit2.HttpException ?: return e.message ?: fallback
        if (http.code() == 403) {
            val serverMessage = runCatching {
                val body = http.response()?.errorBody()?.string()
                if (body.isNullOrBlank()) null else org.json.JSONObject(body).optString("message").takeIf { it.isNotBlank() }
            }.getOrNull()
            return serverMessage ?: "Esta mesa pertenece a otro mesero"
        }
        return e.message ?: fallback
    }

    companion object {
        private const val POLL_MS = 10_000L
        /** D5 · B2b (piloto): el plano manda a la cuenta, que es donde se arma el saldo sin red. */
        const val ABRE_PARA_COBRAR = "Abre esta cuenta para cobrarla."
        /** Arreglo #2: cuántas fichas que el Hub niega se prueban antes de rendirse. */
        const val MAX_FICHAS_NEGADAS = 5
        const val SIN_FICHAS = "No hay lugares de barra libres. Intenta de nuevo en un momento."
        const val FICHAS_EN_OTRAS_CAJAS = "Las otras cajas están abriendo cuentas. Intenta de nuevo."
        const val CUENTA_CAMBIO_DE_LUGAR = com.avoqado.pos.tables.domain.CUENTA_CAMBIO_DE_LUGAR
        const val SIN_PERMISO_PARA_ABRIR_CUENTA = "Tu usuario no puede abrir cuentas. Pide a un gerente el permiso de mesas."
    }
}
