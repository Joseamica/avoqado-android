package com.avoqado.pos.auth.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.areatickets.presentation.ConsultaDelPapel
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.InventoryCountSyncCoordinator
import com.avoqado.pos.navigation.MainNavigationState
import com.avoqado.pos.navigation.MainTab
import com.avoqado.pos.navigation.MainTabsPolicy
import com.avoqado.pos.navigation.PestanasAbiertas
import com.avoqado.pos.navigation.loQueHay
import com.avoqado.pos.navigation.mainContentKey
import com.avoqado.pos.navigation.resolveTerminalStartTab
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.payment.domain.PaymentOverlayState
import com.avoqado.pos.pos.presentation.cart.VENTA_A_MEDIAS_NO_SE_GUARDA
import com.avoqado.pos.settings.domain.PosMode
import com.avoqado.pos.settings.domain.PosModeManager
import com.avoqado.pos.timeclock.data.TimeEntryRepository
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import javax.inject.Inject

@HiltViewModel
class AppState @Inject constructor(
    private val secureStorage: SecureStorage,
    private val authRepository: AuthRepository,
    val timeEntryRepository: TimeEntryRepository,
    val roleManager: RoleManager,
    private val planManager: PlanManager,
    private val tpvSettingsRepository: TpvSettingsRepository,
    private val paymentSyncService: PaymentSyncService,
    private val syncOutbox: com.avoqado.pos.core.data.sync.SyncOutbox,
    private val comandasPendientesStore: com.avoqado.pos.printing.data.ComandasPendientesStore,
    private val replayDeComandas: com.avoqado.pos.printing.data.ReplayDeComandasPendientes,
    private val reservationRepository: com.avoqado.pos.reservations.data.ReservationRepository,
    private val tableSyncCoordinator: com.avoqado.pos.tables.data.TableSyncCoordinator,
    private val posModeManager: PosModeManager,
    private val inventoryCountSyncCoordinator: InventoryCountSyncCoordinator,
    private val cashDrawerRepository: com.avoqado.pos.cashdrawer.data.CashDrawerRepository,
    val venueSwitchState: com.avoqado.pos.settings.domain.VenueSwitchState,
    connectivityMonitor: ConnectivityMonitor,
    private val printConfigRepository: com.avoqado.pos.printing.routing.PrintConfigRepository,
    /** «Pagar después» sin red (27-oct): su fila arranca y para con la de los cobros. Default para las pruebas de JVM. */
    private val payLaterQueue: com.avoqado.pos.payment.data.PayLaterQueue? = null,
    /** D8: los carritos guardados se enseñan por sucursal. Default para las pruebas de JVM. */
    private val savedCartsRepository: com.avoqado.pos.pos.data.SavedCartsRepository? = null,
    /** D4 (5-nov): los paquetes vendidos por entregar: su fila arranca y para con la de los cobros. Default para las pruebas de JVM. */
    private val pendingGrantQueue: com.avoqado.pos.customers.data.PendingGrantQueue? = null,
    /** D72: al volver la red se releen los tiempos de servicio si quedó su aviso. Default para las pruebas de JVM. */
    private val serviceCoursesRepository: com.avoqado.pos.tables.data.ServiceCoursesRepository? = null,
    /** R5#2: los cobros de la máquina sin subir o en duda frenan cerrar sesión. Default para las pruebas de JVM. */
    private val cobrosEnMaquinaDao: com.avoqado.pos.maquina.CobroEnMaquinaDao? = null,
    /** C4: la cola propia de la máquina de efectivo arranca y para con la de los cobros. Default para las pruebas de JVM. */
    private val subidaDeLaMaquina: com.avoqado.pos.maquina.SubidaDeLaMaquina? = null,
    /** C5: la máquina de efectivo arranca con la sesión (rescata lo de un proceso muerto y se conecta). Default para las pruebas de JVM. */
    private val maquinaDeEfectivo: com.avoqado.pos.maquina.MaquinaDeEfectivo? = null,
    /** hz:52819893:D4: los cambios por entregar de las mesas se olvidan al cerrar la sesión. Default para las pruebas de JVM. */
    private val avisosDeCambioDeMesa: com.avoqado.pos.payment.presentation.AvisosDeCambioDeMesa? = null,
    /** Huella (hz:45c542ef:D1): baja la lista de la sucursal mientras hay sesión. Default para las pruebas de JVM. */
    private val sincronizadorDeHuellas: com.avoqado.pos.dactilar.SincronizadorDeHuellas? = null,
    /** Huella: la lista y los PINs se vacían al terminar la sesión del aparato (el secreto de la caja se queda). Default para las pruebas de JVM. */
    private val almacenDactilar: com.avoqado.pos.dactilar.AlmacenDactilar? = null,
    /** hz:45c542ef:D4: las checadas que el SERVIDOR no aceptó suman en «por revisar». Default para las pruebas de JVM. */
    private val colaDeChecadas: com.avoqado.pos.timeclock.data.ColaDeChecadas? = null,
    /** hz:45c542ef:D4: suelta la sesión de quien ya salió y subió lo suyo. Default para las pruebas de JVM. */
    private val sesionesDeLaCaja: com.avoqado.pos.auth.data.SesionesDeLaCaja? = null,
    /** hz:7f6c365e:D1: a quién le falta terminar una cancelación de cobro (conserva su sesión). Default para las pruebas de JVM. */
    private val cancelacionDeCobro: com.avoqado.pos.payment.data.CancelacionDeCobroCoordinator? = null,
) : ViewModel() {

    /**
     * Member injection keeps the existing pure-JVM constructor callers usable;
     * Hilt supplies the process singleton in production.
     */
    @Inject
    lateinit var deviceCapabilitySyncCoordinator:
        com.avoqado.pos.customerdisplay.DeviceCapabilitySyncCoordinator

    /**
     * El motor de la merma. Por miembro, igual que [deviceCapabilitySyncCoordinator], para no romper
     * a quien construye este ViewModel a mano en las pruebas de JVM.
     */
    @Inject
    lateinit var wasteSyncCoordinator: com.avoqado.pos.inventory.waste.data.WasteSyncCoordinator

    /**
     * Etapa 3 del KDS (3.5, D12): el transporte de la red local y el hub Premium viven con la app; aquí sólo se
     * encienden y apagan. Por miembro, como [wasteSyncCoordinator], para no romper a quien construye este ViewModel a
     * mano en las pruebas de JVM.
     */
    @Inject
    lateinit var transporteLan: com.avoqado.pos.core.data.lan.TransporteLan

    /** hz:74e85c6b:D2: ¿hay en qué sacar el papel de respaldo? ([avisoDeCocinaSinRed]). Por miembro, como [transporteLan]. */
    @Inject
    lateinit var printerService: com.avoqado.pos.printing.data.PrinterService

    @Inject
    lateinit var lanHubService: com.avoqado.pos.core.data.lan.LanHubService

    /** Etapa 3 del KDS (3.5, D7): las entregas por WiFi que quedaron en disco se retoman al abrir. */
    @Inject
    lateinit var replayDeEntregasKds: com.avoqado.pos.printing.data.ReplayDeEntregasKds

    /** hz:ffa5d034:D3: el gerente ve en el panel que una impresora de cocina no imprime. Por miembro, como [transporteLan]. */
    @Inject
    lateinit var reporteDePendientes: com.avoqado.pos.printing.data.ReporteDePendientes

    @Inject
    lateinit var preparationDelivery: com.avoqado.pos.kds.data.PreparationDeliveryService

    /** D6 de Flautas (opción B): qué pantallas de cocina no están conectadas a internet (lo dice el servidor), para la franja fija. Por miembro. */
    @Inject
    lateinit var estadoDePantallas: com.avoqado.pos.kds.data.EstadoDePantallasDeCocina

    /**
     * La marca del negocio en la pantalla del cliente (nombre y logo en reposo). Por miembro, como las de arriba; en Windows
     * Guice la inyecta igual. Se pone al día en cada cambio de sesión ([notifyDeviceSessionChanged]).
     */
    @Inject
    lateinit var customerDisplayState: com.avoqado.pos.customerdisplay.CustomerDisplayState

    @Inject
    lateinit var solicitudesDeTarjeta: com.avoqado.pos.giftcards.data.ResolutorDeSolicitudesDeTarjeta

    /** El kiosco de check-in: al cambiar de sucursal olvida la lista de la clase (es de la anterior). */
    @Inject
    lateinit var kioskState: com.avoqado.pos.kiosk.domain.KioskState

    /**
     * La sucursal que el kiosco vio por última vez. Sólo un CAMBIO real lo reinicia: este aviso también corre por
     * otras causas (pestañas, rol) y reiniciar ahí le borraría el teclado a quien está tecleando. Arranca con la sesión
     * guardada, para que hasta el primer aviso (p. ej. cerrar sesión recién abierta la app) cuente como cambio (Codex r4).
     */
    private var kioskVenue: String? = sesionDelKiosco()

    init {
        colaDeChecadas?.sucursal?.value = secureStorage.venueId   // y en cada [notifyDeviceSessionChanged]
    }

    private fun sesionDelKiosco(): String? = if (secureStorage.isLoggedIn) secureStorage.venueId else null

    private fun detenerRedLocal() {
        if (::preparationDelivery.isInitialized) preparationDelivery.stop()
        if (::lanHubService.isInitialized) lanHubService.stop()
        if (::transporteLan.isInitialized) transporteLan.detener()
        if (::replayDeEntregasKds.isInitialized) replayDeEntregasKds.detener()
        if (::estadoDePantallas.isInitialized) estadoDePantallas.detener()
    }

    private fun notifyDeviceSessionChanged() {
        if (::solicitudesDeTarjeta.isInitialized) {
            solicitudesDeTarjeta.onSessionChanged(_isLoggedIn.value)
        }
        // La marca del negocio en la pantalla del cliente (QA F2-1): antes sólo se ponía al volver la app al frente, así que
        // tras iniciar sesión el reposo seguía con la de Avoqado. Sin sesión queda vacía ⇒ la de Avoqado, a propósito.
        if (::customerDisplayState.isInitialized) {
            customerDisplayState.setVenueBranding(secureStorage.venueDisplayName, secureStorage.venueLogo)
        }
        if (::kioskState.isInitialized) {
            val venue = sesionDelKiosco()
            if (venue != kioskVenue) kioskState.forgetRoster()
            kioskVenue = venue
        }
        tableSyncCoordinator.onSessionChanged()
        // Codex ANDROID r1 A-8: los contadores y la cuarentena de «Pagar después» siguen a la sucursal de la sesión.
        payLaterQueue?.alCambiarLaSesion()
        pendingGrantQueue?.alCambiarLaSesion()
        colaDeChecadas?.sucursal?.value = secureStorage.venueId
        // D40: y lo que la cola del cajón de ESTA sucursal todavía va a subir.
        cashDrawerRepository.recontarMovimientosPorSubir()
        // D8: y los carritos guardados (también al entrar y salir, no sólo al cambiar de sucursal).
        savedCartsRepository?.alCambiarLaSesion()
        syncOutbox.refreshQ15Observation()
        if (::deviceCapabilitySyncCoordinator.isInitialized) {
            deviceCapabilitySyncCoordinator.onSessionChanged()
        }
    }

    private var inventorySyncRunning = false
    private var inventorySyncVenue: String? = null

    private fun startInventorySyncIfNeeded() {
        if (!secureStorage.isLoggedIn) return
        val venue = secureStorage.venueId
        if (inventorySyncRunning && inventorySyncVenue == venue) return
        inventoryCountSyncCoordinator.start(viewModelScope)
        // La merma vive con la sesión, como el conteo: su motor arranca y para con ella.
        if (::wasteSyncCoordinator.isInitialized) wasteSyncCoordinator.start(viewModelScope)
        inventorySyncRunning = true
        inventorySyncVenue = venue
    }

    private fun stopInventorySync() {
        inventoryCountSyncCoordinator.stop()
        if (::wasteSyncCoordinator.isInitialized) wasteSyncCoordinator.stop()
        inventorySyncRunning = false
        inventorySyncVenue = null
    }

    /** Offline-first Corte B: replay del outbox de comandas + reconciliación. */
    private fun startOfflineOutbox() {
        secureStorage.venueId?.let { venueId ->
            // El observador Q15 debe capturar la identidad/epoch ya sincronizados.
            tableSyncCoordinator.start()
            // hz:fa9f0001:D3 (dirección A): la cola arranca con sus disparadores; no manda `sync/intents` hasta que el token de ESTE
            // cambio de sucursal quede ligado (lo intenta ella misma si hace falta). Al ligarse, se pide la pasada.
            syncOutbox.ligarLaSucursal = { authRepository.ligarSiFalta() }
            syncOutbox.start(venueId)
            authRepository.ligaDeLaSucursal?.takeIf { !it.isCompleted }?.let { liga ->
                viewModelScope.launch {
                    liga.join()
                    if (!secureStorage.sucursalPorLigar() && secureStorage.isLoggedIn && secureStorage.venueId == venueId) {
                        syncOutbox.replayNow(venueId)
                    }
                }
            }
            // 🔴 La comanda que no salió: se recupera lo guardado de ESTE venue y se arranca el
            // reloj que la reintenta sola. Es lo que hace que salga al prender la impresora, sin
            // que nadie tenga que tocar un botón. Ver [ReplayDeComandasPendientes].
            comandasPendientesStore.cargar(venueId)
            replayDeComandas.iniciar(viewModelScope)
            if (::reporteDePendientes.isInitialized) reporteDePendientes.iniciar(viewModelScope + Dispatchers.Default)
            // Etapa 3 del KDS (3.4): la config de impresión entra YA (la guardada si no hay red): la banda de «Sin
            // conexión» tiene que poder decir qué estaciones salen en papel desde el primer minuto, no desde la primera
            // comanda. `topeMs = 0` = no espera a la red; la descarga sigue sola.
            viewModelScope.launch { printConfigRepository.refreshConTope(venueId, topeMs = 0) }
            // Etapa 3 del KDS (3.5, D12): la red local sigue a la sucursal. Idempotente por venue; con otra reinicia.
            if (::lanHubService.isInitialized) lanHubService.sincronizarVenue(venueId)
            if (::transporteLan.isInitialized) transporteLan.iniciar(venueId)
            if (::estadoDePantallas.isInitialized) estadoDePantallas.iniciar(viewModelScope, venueId)
            // D12 (paso 2): el hub Premium vive con la sesión, no sólo con el plano de Mesas, para que otra caja de
            // Mostrador pueda pedir el candado de una cuenta. Falla abierto como Mesas; idempotente por venue.
            if (::lanHubService.isInitialized && planManager.hasFeature("OFFLINE_LAN_HUB")) lanHubService.start()
            if (::preparationDelivery.isInitialized) preparationDelivery.start(venueId)
            // Ronda 2 (N2): una pasada al abrir y luego cada 10 s para las pantallas y cada minuto para el papel (hz:74e85c6b:D2).
            // Idempotente: con otra sucursal sólo cambia a cuál apunta. Su lazo atrapa todo menos la cancelación (N6: al cerrar
            // sesión no hay «tropezó» falso). Fuera del hilo de la pantalla: con muchas pendientes, armarlas es trabajo.
            if (::replayDeEntregasKds.isInitialized) replayDeEntregasKds.iniciar(viewModelScope + Dispatchers.Default, venueId)
            // Huella (hz:45c542ef:D1): la lista de la sucursal se baja sola con el lector listo. Idempotente por venue.
            sincronizadorDeHuellas?.arrancar(venueId)
        }
    }

    /**
     * Fire-and-forget settings refresh (carries the venue's plan block) +
     * tab recompute once it lands. Never blocks login/startup; errors are
     * swallowed inside the repository → plan stays as-is → fail-open.
     */
    private var settingsRefreshJob: Job? = null

    /**
     * ON_RESUME y la reconexión NO se apilan sobre uno en vuelo (evita ráfagas). El login sí lo reemplaza
     * ([replaceInFlight]): descartar el suyo dejaba a la sesión nueva con los ajustes de la anterior, y la respuesta
     * vieja ya no puede escribir nada (boleto por petición en [TpvSettingsRepository]).
     */
    private fun refreshPlanAndSettings(
        rebuildNavigation: Boolean = true,
        replaceInFlight: Boolean = false,
        /** Arranque con sesión o login: la compuerta del papel del aparato olvida el «Ahora no» (D3). */
        sesionNueva: Boolean = false,
    ) {
        if (replaceInFlight) settingsRefreshJob?.cancel() else if (settingsRefreshJob?.isActive == true) return
        settingsRefreshJob = viewModelScope.launch {
            tpvSettingsRepository.refreshSettings()
            if (_isLoggedIn.value) {
                // D17: rehacer la navegación borra el carrito. Tras `/settings` del arranque o del login se hace todo lo de
                // refreshTabs(), pero la pantalla sólo se rehace si lo que no escucha cambió desde que se montó; iguales, sin red
                // o con error, la venta empezada en esos segundos se queda. Si cambió se rehace también con venta a medias, que queda
                // en «Carritos guardados» (hz:d4b40380:D1); no rehacer ahí no basta, ver
                // docs/audit/2026-11-21-venta-borrada-al-iniciar-sesion/promesa.md.
                if (rebuildNavigation) refreshTabs(rehacerLaPantalla = loQueLaPantallaNoEscucha() != fotoDeLaPantalla) else releerLasPestanas()
                pedirConsultaDelPapel(sesionNueva)
            }
        }
    }

    /**
     * D17: lo que `/settings` (u otro camino, como el sondeo de la pantalla del cliente) puede cambiar y la pantalla sólo lee
     * al montarse: sucursal, rol, permisos (en cualquier orden) y qué funciones da el plan. «Calendario» no va: la barra ya lo escucha
     * ([_reservationsEnabled]) y rehacer se llevaría la venta (hz:d3f49dab:D1). El plan se compara por lo que da, no por la foto guardada: ésta
     * trae la hora de lectura, que cambia en cada respuesta. La terminal, el papel de vales y el modo no van: ya están en la
     * llave y la cambian solos.
     */
    private fun loQueLaPantallaNoEscucha(): List<Any?> = listOf(
        secureStorage.venueId,
        secureStorage.userRole,
        secureStorage.venuePermissions.toSet(),
        PlanManager.FEATURE_REQUIRED_TIER.keys.filter(planManager::hasFeature),
    )

    /** D17: con qué se montó la pantalla: al crearse y en cada reconstrucción de verdad ([refreshTabs]). */
    private var fotoDeLaPantalla: List<Any?> = loQueLaPantallaNoEscucha()

    /** hz:1f4cd856:D1: para quién se montó la pantalla, con su venta a medias. Si entra otra persona, se rehace (ver el `init`). */
    private var personaDeLaPantalla: String? = secureStorage.userId

    /**
     * D3: los momentos en que la compuerta del papel del aparato vuelve a preguntar, y sólo ésos: arranque con sesión,
     * login, red recuperada y volver a primer plano (los tres pasan por [refreshPlanAndSettings]) y cambio de sucursal
     * ([refreshTabs]). Nunca detiene una venta: si alguien vende antes de contestar, la pregunta sale en el siguiente.
     */
    private val _consultaDelPapel = MutableStateFlow(ConsultaDelPapel())
    val consultaDelPapel: StateFlow<ConsultaDelPapel> = _consultaDelPapel.asStateFlow()
    private var sucursalDelPapel: String? = null

    private fun pedirConsultaDelPapel(sesionNueva: Boolean = false) {
        sucursalDelPapel = secureStorage.venueId
        _consultaDelPapel.update { ConsultaDelPapel(vez = it.vez + 1, sesion = if (sesionNueva) it.sesion + 1 else it.sesion) }
    }

    /**
     * D3: el aparato cambió su papel en los vales. La navegación ya lo tiene (se aplicó con la respuesta del guardado, Codex
     * final #1); esto sólo pone al día lo demás. Sin reconstruir pestañas: con los mismos valores la llave no cambia.
     */
    fun alCambiarElPapel() {
        if (_isLoggedIn.value) refreshPlanAndSettings(rebuildNavigation = false, replaceInFlight = true)
    }

    /** A refreshed entitlement must not change the NavHost key or discard the current sale. */
    fun refreshPaidAccess() {
        if (_isLoggedIn.value) refreshPlanAndSettings(rebuildNavigation = false)
    }

    /**
     * D72: relee los tiempos de servicio. Va en su propio trabajo: si la relectura tumba la bandera del servidor (la cocina
     * contesta 500), esa caída no la cancela (Codex r1 #1). Entre una y otra espera 1 min, y el doble cada vez (tope 15 min):
     * lo que se pide durante la espera no se pierde (Codex r2 #1), se hace al terminar si sigue el aviso con red. Así el rebote
     * de un servidor que falla (bandera abajo → ping → arriba) no la repite en ciclo ni hace parpadear «Sin conexión» cada
     * minuto, y un aviso que no cambia no se relee solo.
     */
    private fun releerTiempos(tiempos: com.avoqado.pos.tables.data.ServiceCoursesRepository) {
        if (releyendoTiempos?.isActive == true) { otraRelecturaDeTiempos = true; return }
        releyendoTiempos = viewModelScope.launch {
            delay(1000)
            var espera = 60_000L
            do {
                otraRelecturaDeTiempos = false
                val venueId = secureStorage.venueId
                if (!_isLoggedIn.value || venueId == null || !avisoDeTiemposConRed) break
                tiempos.refresh(venueId)
                delay(espera)
                espera = (espera * 2).coerceAtMost(15 * 60_000L)
            } while (otraRelecturaDeTiempos)
        }
    }

    /**
     * Al cerrar la sesión (a mano o porque expiró) se sueltan los ajustes de la sucursal y se cancela el refresco en vuelo:
     * si no, la siguiente sesión arranca con la propina, las estrellas y el PIN de gerente de la anterior.
     */
    private fun soltarAjustesDeLaSesion() {
        settingsRefreshJob?.cancel()
        settingsRefreshJob = null
        tpvSettingsRepository.clearCache()
        avisosDeCambioDeMesa?.vaciar()
    }

    private val _isLoggedIn = MutableStateFlow(secureStorage.isLoggedIn)
    val isLoggedIn: StateFlow<Boolean> = _isLoggedIn.asStateFlow()

    init {
        // hz:fa9f0001:D3 (dirección A): los ajustes de la sucursal nueva llegaron después de la ventana: sólo las pestañas.
        authRepository.alLlegarAjustesDeLaSucursal = {
            if (_isLoggedIn.value) releerLasPestanas()
        }
        // Reactive logout: a wiped session (failed refresh) now routes the user
        // to Landing instead of leaving a zombie session behind.
        viewModelScope.launch {
            secureStorage.sessionInvalidated.collect { generacionDelCierre ->
                // D4: el aviso se procesa en el hilo principal, después. Si mientras tanto entró otra persona (PIN), el
                // cierre ya no es de quien está: no se le apaga nada.
                if (!secureStorage.siSigueLaGeneracion(generacionDelCierre)) return@collect
                anotarLoQueHabia()
                avisarDelCierre()
                soltarAjustesDeLaSesion()
                tableSyncCoordinator.onSessionInvalidated()
                stopInventorySync()
                detenerRedLocal()
                // Huella (hz:45c542ef:D1): la lista y los PINs no sobreviven a la sesión del aparato; el secreto de la caja sí. Vaciar abre
                // y escribe el archivo cifrado: fuera del hilo de pantalla, y antes de dar la sesión por cerrada (revisión final, menor 4).
                sincronizadorDeHuellas?.detener()
                almacenDactilar?.let { almacen -> withContext(Dispatchers.IO) { almacen.vaciar() } }
                // Codex windows r2 #5: mientras se vaciaba pudo entrar otra persona; a ella no se le apaga la sesión.
                if (!secureStorage.siSigueLaGeneracion(generacionDelCierre) { _isLoggedIn.value = false }) return@collect
                notifyDeviceSessionChanged()
            }
        }
    }

    /** Cobrar muestra también los fallidos que siguen requiriendo revisión, aunque haya red. */
    val pendingPaymentCount: StateFlow<Int> = combine(paymentSyncService.pendingCount, paymentSyncService.failedCount) {
        pending, failed -> pending + failed
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val failedPaymentCount: StateFlow<Int> = paymentSyncService.failedCount

    /**
     * Operaciones offline esperando replay: outbox de mesas + cola de pagos + cuentas de «Pagar después» + paquetes por entregar +
     * ingresos, retiros, aperturas y cierres de caja sin subir (D40: antes la cajera no los veía en «N por sincronizar»).
     */
    val offlinePendingCount: StateFlow<Int> = combine(
        syncOutbox.pendingCount,
        paymentSyncService.pendingCount,
        payLaterQueue?.porSubir ?: kotlinx.coroutines.flow.flowOf(0),
        pendingGrantQueue?.porEntregar ?: kotlinx.coroutines.flow.flowOf(0),
        // Al suscribirse (la app recién abierta con una cola de antes) se cuenta; al cambiar la sesión, `notifyDeviceSessionChanged`.
        cashDrawerRepository.movimientosPorSubir.onStart { cashDrawerRepository.recontarMovimientosPorSubir() },
    ) { intents, payments, cuentas, paquetes, caja -> intents + payments + cuentas + paquetes + caja }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = 0,
        )

    /**
     * 🔴 LA ESPERA DE LOS COBROS SE DICE, NO SE DEDUCE (P2-4).
     *
     * Cuando la apertura de la caja no llega al servidor, los cobros encolados esperan a propósito
     * (ver `losCobrosPuedenSalir`) — pero la red está bien, así que el banner de «sin conexión» NO
     * sale y el cajero, que está en Cobrar y no en Caja, sólo ve subir un contador de pendientes
     * que va a leer como «no hay internet». Un estado que sólo vive en un `Log.w` no lo puede
     * resolver nadie.
     *
     * `null` = no hay nada que decir. La banda es la MISMA de siempre: ámbar, nunca roja.
     */
    val avisoDeCobrosRetenidos: StateFlow<String?> = combine(
        cashDrawerRepository.estadoDeLosCobros,
        // Efectivo sin red en el turno correcto: mientras un cierre espera a SUS ventas, eso es lo que se dice (es lo que el
        // cajero puede entender: «el cierre espera a que suban N ventas»), y si no, lo de la apertura como siempre.
        cashDrawerRepository.cierreEsperaVentas,
    ) { estado, ventasPorSubir ->
        com.avoqado.pos.cashdrawer.data.textoDelCierreQueEspera(ventasPorSubir)
            ?: com.avoqado.pos.cashdrawer.data.textoDeCobrosRetenidos(estado)
    }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = null,
        )

    /**
     * Etapa 3 del KDS (3.5, D11): sin red, las estaciones «sólo pantalla» salen en papel si la pantalla no contesta; la
     * banda lo dice fijo — nunca en rojo, nunca un aviso por comanda — SALVO en la tablet que ES la pantalla (receptor
     * vivo): ahí es cierto para las cajas y confuso para la cocina. Tampoco en la caja que no tiene en qué imprimirlo (hz:74e85c6b:D2).
     * `by lazy`: combina con [transporteLan] y [printerService], que Hilt inyecta por miembro DESPUÉS del constructor.
     */
    val avisoDeCocinaSinRed: StateFlow<String?> by lazy {
        combine(printConfigRepository.config, transporteLan.receptorActivo, printerService.savedPrinters) { config, esPantalla, guardadas ->
            if (esPantalla || !com.avoqado.pos.printing.presentation.hayEnQueSacarRespaldo(guardadas, config)) null
            else com.avoqado.pos.printing.routing.KitchenDeliveryPolicy.avisoSinRed(config)
        }.stateIn(scope = viewModelScope, started = SharingStarted.WhileSubscribed(5_000), initialValue = null)
    }

    /** D11: tras 3 entregas seguidas sin acuse a una estación, «La pantalla de Barra no se alcanza por el WiFi», con o sin internet. */
    val avisoDeRacha: StateFlow<String?> by lazy {
        combine(printConfigRepository.config, transporteLan.racha.sinAlcance) { config, sinAlcance ->
            com.avoqado.pos.printing.routing.KitchenDeliveryPolicy.avisoDeRacha(sinAlcance, config)
        }.stateIn(scope = viewModelScope, started = SharingStarted.WhileSubscribed(5_000), initialValue = null)
    }

    /**
     * D6 de Flautas (opción B): «La pantalla de cocina de COCINA 1 no está conectada a internet», según el SERVIDOR (la caja
     * ya no avisa «No salió» orden por orden cuando la venta está en el servidor). La banda sólo lo enseña CON red: sin red
     * no se afirma nada del servidor. `by lazy`: [estadoDePantallas] se inyecta por miembro después del constructor.
     */
    val avisoDePantallas: StateFlow<String?> by lazy {
        if (!::estadoDePantallas.isInitialized) return@lazy kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
        estadoDePantallas.sinInternet
            .map { com.avoqado.pos.printing.routing.KitchenDeliveryPolicy.avisoDePantallasSinInternet(it) }
            .stateIn(scope = viewModelScope, started = SharingStarted.WhileSubscribed(5_000), initialValue = null)
    }

    val showOfflineBanner: StateFlow<Boolean> = combine(
        connectivityMonitor.isConnected,
        connectivityMonitor.isServerReachable,
    ) { connected, serverReachable -> !connected || !serverReachable }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = false,
        )

    /**
     * Operaciones offline RECHAZADAS por el server al reconectar (cuarentena):
     * un cobro/ronda que el reducer refutó necesita revisión del gerente.
     * Persiste aunque vuelva la conexión — es la superficie que arregla el
     * "rechazo silencioso" (el contador antes no lo consumía nadie).
     */
    val syncRejectedCount: StateFlow<Int> = syncOutbox.rejectedCount

    /**
     * Todo lo que requiere conciliación humana, aunque la red ya haya vuelto.
     *
     * Las reservas que dejó la cola de una versión anterior entran aquí a propósito (D6 · A: ya no se mandan): sin sumarlas
     * la cuarentena las listaría, pero nadie tendría motivo para abrirla.
     */
    val reservationQuarantinedCount: kotlinx.coroutines.flow.Flow<Int> get()=reservationRepository.quarantinedCount

    /** Lo de las colas propias que una persona tiene que ver: «Pagar después», paquetes cobrados sin entregar (D4) y checadas sin aceptar. */
    val payLaterReviewCount: kotlinx.coroutines.flow.Flow<Int> = combine(
        payLaterQueue?.porRevisar ?: kotlinx.coroutines.flow.flowOf(0),
        pendingGrantQueue?.porRevisar ?: kotlinx.coroutines.flow.flowOf(0),
        colaDeChecadas?.porRevisar ?: kotlinx.coroutines.flow.flowOf(emptyList()),
    ) { cuentas, paquetes, checadas -> cuentas + paquetes + checadas.size }

    val reconciliationCount: StateFlow<Int> by lazy {
        // Los cobros en efectivo interrumpidos (la app murió a media petición) también piden a una persona.
        val interrumpidos = if (::cashPaymentRepositoryParaAvisos.isInitialized) {
            cashPaymentRepositoryParaAvisos.observarSinConfirmar().map { it.size }
        } else {
            kotlinx.coroutines.flow.flowOf(0)
        }
        combine(
            syncOutbox.rejectedCount,
            paymentSyncService.failedCount,
            reservationRepository.quarantinedCount,
            interrumpidos,
            syncOutbox.q15ReviewCount,
        ) { rejected, failed, reservas, cobros, revisiones -> rejected + failed + reservas + cobros + revisiones }
            // «Pagar después» rechazadas o creadas por otro importe: una persona las ve y decide.
            .combine(payLaterReviewCount) { otras, cuentas -> otras + cuentas }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = 0,
            )
    }

    val q15HistoryUnavailable:StateFlow<Boolean> get()=syncOutbox.q15HistoryUnavailable

    /** Por miembro, como [deviceCapabilitySyncCoordinator]: no rompe a quien construye este ViewModel a mano. */
    @Inject
    lateinit var cashPaymentRepositoryParaAvisos: com.avoqado.pos.payment.data.CashPaymentRepository

    /** hz:e218a244:D1: «La venta de $X que estaba en «Cobrar» quedó en «Carritos guardados»», para quien está en la pantalla nueva. */
    private val _avisoAlCambiarDePersona = MutableStateFlow<String?>(null)
    val avisoAlCambiarDePersona: StateFlow<String?> = _avisoAlCambiarDePersona.asStateFlow()
    fun cerrarAvisoAlCambiarDePersona() { _avisoAlCambiarDePersona.value = null }

    /**
     * hz:e218a244:D1: la venta a medias de la pestaña «Cobrar» de la pantalla montada. La anota esa pestaña al pintarse (nunca otro
     * carrito, como el de una mesa); [refreshTabs] la usa y la borra al rehacer, y un inicio de sesión también la borra.
     */
    @Volatile var carritoDeCobrar: Pair<Any, () -> String?>? = null
        private set
    @Volatile private var motivoDelCarrito: (() -> String?)? = null
    @Volatile private var ventaDelCarrito: (() -> Boolean)? = null

    fun anotarCarritoDeCobrar(
        duenio: Any, guardar: () -> String?, motivoParaNoSalir: () -> String? = { null }, hayVenta: () -> Boolean = { false },
    ) {
        carritoDeCobrar = duenio to guardar
        motivoDelCarrito = motivoParaNoSalir
        ventaDelCarrito = hayVenta
    }

    /** ¿«Cobrar» tiene una venta viva? Se pregunta aquí y no en la pantalla: al girar la tablet ella se arma de nuevo y la venta sigue. */
    fun hayVentaEnCobrar(): Boolean = carritoDeCobrar != null && ventaDelCarrito?.invoke() == true

    /** Lo que frena «Cambiar usuario» antes del PIN (un cobro parcial, vales con abono…), o null. */
    fun motivoParaNoCambiarUsuario(): String? = if (carritoDeCobrar == null) null else motivoDelCarrito?.invoke()

    /** La pantalla que se desmonta (cambio de modo, de terminal…) suelta SU carrito, nunca el que ya anotó la nueva (Codex r2 #1). */
    fun soltarCarritoDeCobrar(duenio: Any?) { if (duenio != null && carritoDeCobrar?.first == duenio) carritoDeCobrar = null }

    private val _sessionGuardMessage = MutableStateFlow<String?>(null)
    val sessionGuardMessage: StateFlow<String?> = _sessionGuardMessage.asStateFlow()

    /**
     * hz:77a30fe8:D8: el SERVIDOR cerró la sesión (sucursal suspendida, llave vencida…). La venta a medias se perdía sin avisar: se guarda
     * con las reglas de «entró otra persona», ANTES de soltar nada (después, los carritos guardados ya no saben de qué sucursal es), y se
     * dice el motivo y dónde quedó. El cierre a mano ([onLogout]) suelta antes su carrito: sigue como estaba.
     */
    private fun avisarDelCierre() {
        val motivo = secureStorage.motivoDelCierre?.takeIf { it.isNotBlank() }
        secureStorage.motivoDelCierre = null
        val venta = carritoDeCobrar?.second?.invoke()
        carritoDeCobrar = null
        // La mesa o cuenta abierta que se estaba cobrando (la venta de «Cobrar» ya lo dice en su propio aviso).
        val cuenta = PaymentOverlayState.avisoSiSeCierraLaSesion?.takeIf { PaymentOverlayState.isPaying.value }?.invoke()
        PaymentOverlayState.avisoSiSeCierraLaSesion = null
        val aviso = listOfNotNull(motivo, cuenta, venta).joinToString("\n\n").ifEmpty { return }
        avisoDelCierre = aviso
        _sessionGuardMessage.value = aviso
    }
    private var avisoDelCierre: String? = null

    fun tituloDelAviso(texto: String): String = when (texto) {
        avisoDelCierre -> "Se cerró la sesión"
        VENTA_A_MEDIAS_NO_SE_GUARDA -> "Venta a medias"
        else -> "Sincronización pendiente"
    }

    private val _reservationsEnabled = MutableStateFlow(secureStorage.reservationsEnabled)

    // Bumped on login/logout/venue-switch so the visibleTabs combine re-emits
    // even when reservations/venueMode didn't change but the role did.
    private val _roleVersion = MutableStateFlow(0)
    private val _accessVersion = MutableStateFlow(0)

    init {
        // hz:d3f49dab:D1: el dueño puso o quitó «Calendario», lo activaron en otra caja o cambió el plan: sólo la barra, sin rehacer la pantalla.
        tpvSettingsRepository.alGuardarLosAjustes = ::releerLasPestanas
    }

    /** Las pestañas se calculan otra vez con lo guardado; si salen las mismas, nadie se entera. */
    private fun releerLasPestanas() {
        _reservationsEnabled.value = secureStorage.reservationsEnabled
        _accessVersion.update { it + 1 }
    }

    val visibleTabs: StateFlow<List<MainTab>> = combine(
        _reservationsEnabled,
        _roleVersion,
        posModeManager.currentMode,
        _accessVersion,
    ) { _, _, posMode, _ ->
        // El interruptor se lee de donde se guarda, no de la copia: _reservationsEnabled sólo AVISA que cambió. «Activar
        // reservas» desde Mostrador guarda el interruptor y cambia el modo; ese cambio rearma toda la navegación antes de
        // que la pantalla llame refreshTabs(), y con la copia vieja el Calendario no salía (hz:0cf0dda9:D4, WINDOWS 5-nov).
        computeVisibleTabs(secureStorage.reservationsEnabled, posMode)
    }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = computeVisibleTabs(_reservationsEnabled.value, posModeManager.currentMode.value),
        )

    // Start destination and rebuild key travel in one StateFlow. Keeping them
    // separate creates a race where the NavHost can rebuild with the previous
    // tab while fresh terminal capabilities are arriving.
    val mainNavigation: StateFlow<MainNavigationState> = combine(
        visibleTabs,
        _roleVersion,
        posModeManager.currentMode,
        tpvSettingsRepository.terminalNavigation,
    ) { tabs, roleVersion, posMode, terminal ->
        MainNavigationState(
            startTab = resolveTerminalStartTab(tabs, terminal),
            contentKey = mainContentKey(
                secureStorage.venueId,
                posMode,
                terminal,
                roleVersion,
            ),
        )
    }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = MainNavigationState(
                startTab = resolveTerminalStartTab(
                    visibleTabs.value,
                    tpvSettingsRepository.terminalNavigation.value,
                ),
                contentKey = mainContentKey(
                    secureStorage.venueId,
                    posModeManager.currentMode.value,
                    tpvSettingsRepository.terminalNavigation.value,
                    _roleVersion.value,
                ),
            ),
        )

    /** D72: la relectura automática de los tiempos (incluye su minuto de espera), si hay red y servidor con su aviso, y si
     *  alguien la pidió durante ese minuto. */
    private var releyendoTiempos: Job? = null
    private var avisoDeTiemposConRed = false
    private var otraRelecturaDeTiempos = false

    init {
        viewModelScope.launch {
            combine(connectivityMonitor.isConnected, connectivityMonitor.isServerReachable) { connected, reachable ->
                connected && reachable
            }.distinctUntilChanged().drop(1).collectLatest { ready ->
                if (ready) {
                    delay(1000)
                    refreshPaidAccess()
                }
            }
        }
        // D72: «No se pudieron actualizar los tiempos» sólo se quitaba al reabrir la cuenta. Con red y servidor y ese aviso en
        // pantalla, se releen solos: al volver la red o al aparecer el aviso con la red ya arriba (Codex r1 #2).
        serviceCoursesRepository?.let { tiempos ->
            viewModelScope.launch {
                combine(connectivityMonitor.isConnected, connectivityMonitor.isServerReachable, tiempos.notice) { red, servidor, aviso ->
                    red && servidor && aviso != null
                }.distinctUntilChanged().collect { listo ->
                    avisoDeTiemposConRed = listo
                    if (listo) releerTiempos(tiempos)
                }
            }
        }
        // hz:83064746:D3, hz:1f4cd856:D1: quien rehace la pantalla al entrar otra persona es la sesión instalada, no la ventana que pidió el
        // cambio: con la «×», un cambio de tamaño o el candado quitándose a medias, esa ventana moría antes de avisar y quien entraba
        // seguía con la venta de la anterior. `Main` y no `immediate`: la generación sube dentro del candado de `SecureStorage`.
        viewModelScope.launch(Dispatchers.Main) {
            secureStorage.generacionDeSesion.collect {
                if (_isLoggedIn.value && secureStorage.isLoggedIn && secureStorage.userId != personaDeLaPantalla) refreshTabs()
            }
        }
        if (secureStorage.isLoggedIn) {
            // hz:dcc82294:D4: antes de renovar el token, que sin SERVIDOR tarda hasta 15 s. Anotada después, contaba como cambio de persona:
            // cerraba la mesa que ya se había abierto y tiraba lo que iba en camino.
            tableSyncCoordinator.onSessionChanged()
            viewModelScope.launch {
                // Versiones anteriores podían persistir el venue nuevo junto a
                // un JWT todavía ligado al anterior. sync/intents valida ambos,
                // así que reparar debe ocurrir antes de cualquier replay.
                // Este init vive después de los StateFlow que refreshTabs toca:
                // con Dispatchers.Main.immediate el bloque puede avanzar durante
                // la construcción y no debe observar propiedades sin inicializar.
                authRepository.repairCurrentVenueBinding()
                startInventorySyncIfNeeded()
                paymentSyncService.start()
                payLaterQueue?.start()
                pendingGrantQueue?.start()
                sesionesDeLaCaja?.start()
                subidaDeLaMaquina?.start()
                maquinaDeEfectivo?.arrancar()
                startOfflineOutbox()
                refreshPlanAndSettings(sesionNueva = true)
            }
        } else {
            // Huella (hz:45c542ef:D1, Codex windows r1 #5): sin sesión del aparato no quedan lista ni cajita, aunque el proceso muriera
            // entre guardar el cierre de sesión y vaciarlas. El lector y el secreto de cada caja se quedan. Fuera del hilo de pantalla.
            almacenDactilar?.let { almacen -> viewModelScope.launch(Dispatchers.IO) { almacen.vaciar() } }
        }
    }

    private fun computeVisibleTabs(
        reservationsEnabled: Boolean,
        posMode: PosMode = PosMode.RETAIL,
    ): List<MainTab> = MainTabsPolicy.visibleTabs(
        reservationsEnabled = reservationsEnabled,
        // Gate del plan: si el venue no tiene reservas, el toggle local no basta.
        planAllowsReservations = planManager.hasFeature("RESERVATIONS"),
        posMode = posMode,
        canAccessPOS = roleManager.canAccessPOS,
        canAccessInventory = roleManager.canAccessInventory,
        canAccessTransactions = roleManager.canAccessTransactions,
    )

    /**
     * hz:7f6c365e:D4: lo que la app traía entre manos al dejar la pantalla. Se anota ANTES de que la sesión nueva mande lo suyo (el registro de
     * este aparato sale en ese instante): eso no es de quien se va, y contarlo dejaba su pantalla viva un minuto más.
     */
    private var habiaAlDejarLaPantalla: PestanasAbiertas.Habia? = null

    private fun anotarLoQueHabia() {
        habiaAlDejarLaPantalla = habiaAlDejarLaPantalla ?: loQueHay(venueSwitchState.isSwitching.value)
    }

    internal fun loQueHabia(): PestanasAbiertas.Habia =
        (habiaAlDejarLaPantalla ?: loQueHay(venueSwitchState.isSwitching.value)).also { habiaAlDejarLaPantalla = null }

    fun refreshTabs(
        /** D17: `false` = todo lo demás igual, pero la llave se queda (la pantalla no se rehace y la venta tampoco se borra). */
        rehacerLaPantalla: Boolean = true,
    ) {
        if (rehacerLaPantalla) {
            anotarLoQueHabia()
            // hz:e218a244:D1: rehacer destruye el carrito, así que antes se guarda su venta a medias en «Carritos guardados», entre
            // OTRA persona o la misma con otros permisos o plan (hz:d4b40380:D1). En otra sucursal la venta se termina a
            // propósito: su cliente es de la anterior.
            // El carrito anotado es el de ESTA pantalla (lo anota la pestaña «Cobrar» al pintarse) y se borra aquí: la pantalla nueva
            // anota el suyo. El aviso también es sólo de este relevo (Codex r1 #1 y #2).
            // Con la misma persona y sin venta que guardar no se toca el aviso: es el segundo refresco del candado (Codex r2 #2).
            // Va antes que todo lo demás: poner al día las mesas (abajo) suelta la que se cobraba, y el carrito ya no sabría que esa
            // cuenta es de ella (hz:d4b40380:D1, auditoría r2 #2).
            val persona = secureStorage.userId
            val guardar = carritoDeCobrar?.second
            carritoDeCobrar = null
            if (persona != null && personaDeLaPantalla != null) {
                val aviso = if (secureStorage.venueId == fotoDeLaPantalla.firstOrNull()) guardar?.invoke() else null
                if (aviso != null || persona != personaDeLaPantalla) _avisoAlCambiarDePersona.value = aviso
            }
        }
        _reservationsEnabled.value = secureStorage.reservationsEnabled
        posModeManager.reloadForCurrentVenue()
        // Un cambio de venue debe rearmar los listeners/timer del outbox con
        // el nuevo contexto; start() reinicia cuando cambia el venue activo.
        startOfflineOutbox()
        startInventorySyncIfNeeded()
        // C4: sube lo de la máquina de la sucursal que quedó activa.
        subidaDeLaMaquina?.disparar()
        if (rehacerLaPantalla) {
            fotoDeLaPantalla = loQueLaPantallaNoEscucha()
            personaDeLaPantalla = secureStorage.userId
            _roleVersion.value += 1
        } else {
            _accessVersion.value += 1
        }
        notifyDeviceSessionChanged()
        // D3: cambio de sucursal (el login y los refrescos piden la suya en refreshPlanAndSettings).
        if (sucursalDelPapel != null && secureStorage.venueId != sucursalDelPapel) pedirConsultaDelPapel()
    }

    /**
     * hz:83064746:D6: lo que pide una pantalla al terminar algo («Cambiar usuario», cambiar de sucursal, activar reservas). Rehacerla quita
     * la venta a medias de «Cobrar», así que sólo se rehace si entró otra persona o cambió algo que la pantalla no escucha. Con tu PROPIO
     * PIN y sin cambios, no.
     */
    fun refreshTabsSiCambio() = refreshTabs(
        rehacerLaPantalla = secureStorage.userId != personaDeLaPantalla || loQueLaPantallaNoEscucha() != fotoDeLaPantalla,
    )

    fun onLoginSuccess() {
        // hz:e218a244:D1 (Codex r1 #1 y #2): un carrito o un aviso de la sesión anterior no pasa a la nueva.
        carritoDeCobrar = null
        _avisoAlCambiarDePersona.value = null
        _isLoggedIn.value = true
        notifyDeviceSessionChanged()
        paymentSyncService.start()
        payLaterQueue?.start()
        pendingGrantQueue?.start()
        sesionesDeLaCaja?.start()
        subidaDeLaMaquina?.start()
        maquinaDeEfectivo?.arrancar()
        startOfflineOutbox()
        // refreshTabs rearma una sola generación de inventario para esta sesión/venue.
        refreshTabs()
        // Pull venue settings (incl. the plan block) right after login so
        // plan gates apply without waiting for a venue switch.
        refreshPlanAndSettings(replaceInFlight = true, sesionNueva = true)
    }

    fun onLogout() {
        // D4: el cierre a mano espera (revisar pendientes, vaciar la merma). Si mientras tanto entró otra persona con su
        // PIN, este cierre ya no es suyo: no se le detiene nada ni se le borra la sesión (Codex plan r1 #6).
        val sello = secureStorage.generacion
        // hz:427d8cf9:D4: como «Cambiar usuario»: cerrar soltaba la venta con una parte ya cobrada y quedaba debiendo sin que nadie lo
        // dijera. Se sale cobrando lo que falta o con «Vaciar», que dice cuánto queda. Sólo ésa: los vales con abono no se dejan vaciar.
        motivoParaNoCambiarUsuario()?.takeIf { it == VENTA_A_MEDIAS_NO_SE_GUARDA }?.let { _sessionGuardMessage.value = it; return }
        viewModelScope.launch {
            val venueId = secureStorage.venueId
            // D52 (Codex r1 #4): los cobros de aquí y los de otras sucursales salen de UNA foto, no de restar dos lecturas.
            val cobros = venueId?.let { paymentSyncService.frenoPorSucursal(it) }
            val deOtras = cobros?.deOtras.orEmpty()
            val deAqui = (cobros?.deAqui ?: paymentSyncService.blockingWorkCount()) +
                (venueId?.let { syncOutbox.blockingWorkCount(it) } ?: 0) +
                secureStorage.areaTicketRecoveryCount() +
                // D4: lo mismo los paquetes cobrados por entregar o por revisar.
                (pendingGrantQueue?.bloqueantes(venueId) ?: 0) +
                // Retiro con gerente (Codex r3 #12): la cola del cajón se manda con la sesión que esté; no se cierra encima.
                (venueId?.let { cashDrawerRepository.movimientosSinSubir(it) } ?: 0) +
                // R5#2: los cobros de la máquina suben con una sesión de su sucursal y la credencial de esta PC: no se cierra encima.
                (venueId?.let { cobrosEnMaquinaDao?.pendientes(it) } ?: 0)
            // D52 (a) de la conversación principal: lo de OTRAS sucursales ya no frena. Cerrar sesión no borra los cobros ni la cola de
            // mesas (prueba «cerrar sesion no borra…»): se quedan en el aparato y se resuelven con un usuario de su sucursal. Sólo se avisa.
            if (deAqui > 0) {
                // D34: lo rechazado frena igual, pero el texto dice qué hacer según quién puede resolverlo.
                val conRechazo = rechazadasPorRevisar(paymentSyncService, syncOutbox, pendingGrantQueue, venueId).coerceAtMost(deAqui)
                _sessionGuardMessage.value = when {
                    conRechazo > 0 -> textoDelFrenoConRechazos(deAqui, conRechazo, roleManager.canResolveQuarantine, "cerrar sesión")
                    deAqui == 1 ->
                        "Hay 1 operación sin enviar. Espera a que se sincronice antes de cerrar sesión."
                    else ->
                        "Hay $deAqui operaciones sin enviar. Espera a que se sincronicen antes de cerrar sesión."
                }
                return@launch
            }
            val loQueQueda = textoDeLoQueQuedaDeOtrasSucursales(deOtras, secureStorage.venuesList.associate { it.id to it.name })

            // Spec §5: la merma se intenta subir antes de soltar las sesiones (el servidor toma de ahí a su autor), con un plazo corto. Sin
            // red no retiene el cierre: se queda, con su dueño.
            // hz:45c542ef:D4: sólo se espera la de quien sale. A quien salió antes y todavía le falte la suya no se le cierra su sesión
            // guardada: su merma sale sola en cuanto alguien vuelva a entrar en esta caja. Lo demás ya no puede faltarles: frena arriba.
            var sinNadaPorSubir = secureStorage.sesionesGuardadas.map { it.staffId }
            if (::wasteSyncCoordinator.isInitialized) {
                wasteSyncCoordinator.vaciarAntesDeCerrarSesion(secureStorage.userId)
                sinNadaPorSubir = sinNadaPorSubir.filterNot { wasteSyncCoordinator.faltaSubirDe(it) }
            }
            // hz:5e806e4b:D10 y hz:7f6c365e:D1
            sinNadaPorSubir = sinNadaPorSubir.filterNot { payLaterQueue?.faltaSubirDe(it) == true || cancelacionDeCobro?.faltaSubirDe(it) == true }
            if (!secureStorage.siSigueLaGeneracion(sello)) {
                android.util.Log.w("🔐", "Ya entró otra persona mientras se cerraba la sesión: no se cierra la suya")
                return@launch
            }
            paymentSyncService.stop()
            payLaterQueue?.stop()
            pendingGrantQueue?.stop()
            sesionesDeLaCaja?.stop()
            subidaDeLaMaquina?.stop()
            stopInventorySync()
            syncOutbox.stop()
            // Hub D3: la sesión de mesa se borra ANTES de apagar el hub, así su despedida declara «ninguna» y la libera enseguida.
            tableSyncCoordinator.onSessionInvalidated()
            detenerRedLocal()
            soltarAjustesDeLaSesion()
            // ponytail: los `stop()` de arriba y este borrado no son un solo paso; entre la comprobación y aquí no hay
            // espera, y el borrado igual sólo sale si la sesión sigue siendo la que se cerraba.
            // D52 (a): el aviso de lo que queda sólo si de verdad se cerró (el diálogo vive fuera de la sesión: se ve en la entrada).
            // hz:4e87da3e:D7: la llave se toma ANTES de borrarla, para avisarle al SERVIDOR que cierre la sesión de su lado.
            val suya = secureStorage.refreshToken
            carritoDeCobrar = null // hz:77a30fe8:D8: sólo el cierre que nadie pidió guarda la venta ([avisarDelCierre])
            PaymentOverlayState.avisoSiSeCierraLaSesion = null
            anotarLoQueHabia()
            if (secureStorage.clearSessionSiSigueLaGeneracion(sello)) {
                loQueQueda?.let { _sessionGuardMessage.value = it }
                val llaves = listOf(suya) + sinNadaPorSubir.map { secureStorage.soltarGuardada(it) }
                launch { llaves.forEach { authRepository.avisarCierreAlServidor(it) } }
            }
            _isLoggedIn.value = false
            notifyDeviceSessionChanged()
        }
    }

    fun clearSessionGuard() {
        _sessionGuardMessage.value = null
    }
}

/**
 * D34: lo rechazado que frena cerrar sesión o cambiar de sucursal y que no vuelve a salir solo: lo resuelve un gerente en «Operaciones
 * por revisar». Los cobros fallidos sin revisar, lo que el servidor rechazó de la cola de mesas (el cambio de usuario por PIN ya no los
 * cuenta, D28), los cobros «sin confirmar» que esperan a una persona (D53) y los paquetes por revisar: todo de ESTA sucursal, lo que el
 * gerente encuentra en su pantalla (lo de otra no frena: [textoDeLoQueQuedaDeOtrasSucursales], D52). Se cuenta DIRECTO, nunca restando dos
 * lecturas (Codex r1 #1: un acuse entre las dos inventaba un rechazo).
 */
internal suspend fun rechazadasPorRevisar(
    pagos: PaymentSyncService,
    cola: com.avoqado.pos.core.data.sync.SyncOutbox,
    paquetes: com.avoqado.pos.customers.data.PendingGrantQueue?,
    venueId: String?,
): Int {
    if (venueId == null) return 0
    val paquetesAqui = paquetes?.filas?.value?.count { it.venueId == venueId && it.porRevisar } ?: 0
    // D53: los cobros «sin confirmar» que esperan a una persona también los resuelve el gerente en la misma hoja.
    return pagos.porRevisarDeLaSucursal(venueId) + pagos.sinConfirmarPorRevisar() + cola.rechazadasCount(venueId) + paquetesAqui
}

/**
 * D52 (a) de la conversación principal: lo de OTRAS sucursales ya no frena cerrar sesión (no se borra: se queda en el aparato). Al
 * salir se avisa, honesto, qué queda y dónde. Codex r4 #1, r5 #1 y r6 #1 (la misma familia tres veces; r6 fue la pasada exhaustiva
 * por estado): si una fila sube sola, la resuelve un gerente o se queda retenida sin salida (deuda previa) lo decide el drenado
 * después. Lo único cierto para TODO estado es que no se borra y que, al entrar alguien de su sucursal, se sube o la ve un GERENTE
 * en la hoja (r7: «Pendientes» es de gerente para arriba, `SalesNoticesViewModel.canRead`); eso dice, sin prometer quién la resuelve.
 * Las sucursales que esta sesión no tiene (no están en [nombres], `venuesList`) se dicen sin nombre. PURA.
 */
internal fun textoDeLoQueQuedaDeOtrasSucursales(porSucursal: Map<String, Int>, nombres: Map<String, String>): String? {
    fun frase(n: Int, de: String, quien: String): String {
        val (queda, borra, sube, alguna) = if (n == 1) listOf("Queda 1 operación", "no se borra", "se sube", "queda")
            else listOf("Quedan $n operaciones", "no se borran", "se suben", "alguna queda")
        return "$queda de $de en este aparato ($borra): al entrar alguien de $quien $sube o, si $alguna por revisar, un gerente de " +
            "$quien la ve en $DONDE_SE_RESUELVE."
    }
    val (conocidas, sinAcceso) = porSucursal.filterValues { it > 0 }.entries.partition { it.key in nombres }
    val deConocidas = conocidas.takeIf { it.isNotEmpty() }?.let { c ->
        val n = c.map { nombres.getValue(it.key) }
        val cuales = if (n.size == 1) n.single() else n.dropLast(1).joinToString(", ") + " y " + n.last()
        frase(c.sumOf { it.value }, cuales, if (n.size == 1) n.single() else "cada sucursal")
    }
    val deSinAcceso = sinAcceso.takeIf { it.isNotEmpty() }?.let { s ->
        if (s.size == 1) frase(s.single().value, "otra sucursal", "esa sucursal")
        else frase(s.sumOf { it.value }, "otras sucursales", "cada sucursal")
    }
    return listOfNotNull(deConocidas, deSinAcceso).takeIf { it.isNotEmpty() }?.joinToString(" ")
}

/**
 * D34 (opción «a» de la conversación principal, 12-nov): el texto del freno cuando hay [rechazadas] entre las [total] operaciones que
 * frenan, todas de esta sucursal (lo de otras no frena, D52). El freno se queda (lo de esta sucursal sale con su sesión), pero «resuélvela» sólo
 * se le dice a quien puede: un mesero no puede «Marcar resuelta» ([RoleManager.canResolveQuarantine]), así que se le dice que entre
 * un gerente por «Cambiar usuario», que lo rechazado ya no frena (D28). PURA. [antesDe]: «cerrar sesión» o «cambiar de establecimiento».
 */
internal fun textoDelFrenoConRechazos(total: Int, rechazadas: Int, puedeResolver: Boolean, antesDe: String): String {
    val sinEnviar = (total - rechazadas).coerceAtLeast(0)
    val una = rechazadas == 1
    // D53: no todo lo que espera a un gerente fue rechazado (un cobro «sin confirmar»): se dice «por revisar», como la hoja.
    val rechazo = if (una) "1 operación por revisar" else "$rechazadas operaciones por revisar"
    // Lo de otra sucursal ya no llega aquí (D52): no frena.
    val donde = "en $DONDE_SE_RESUELVE antes de $antesDe"
    if (sinEnviar == 0) {
        return if (puedeResolver) {
            "Hay $rechazo. ${if (una) "Resuélvela" else "Resuélvelas"} $donde."
        } else {
            "Hay $rechazo. Pídele a un gerente que ${if (una) "la" else "las"} resuelva: Más › Cambiar usuario."
        }
    }
    // Codex r2 #1: «lo demás» no siempre sube solo (un vale por imprimir se recupera a mano): se dice «sincroniza o resuelve».
    val cabeza = "Hay $total operaciones pendientes: $rechazo y $sinEnviar más. Sincroniza o resuelve lo demás y"
    return if (puedeResolver) {
        "$cabeza resuelve lo rechazado $donde."
    } else {
        "$cabeza pídele a un gerente que resuelva lo rechazado: Más › Cambiar usuario."
    }
}

/**
 * Dónde lo resuelve un gerente, siempre (Codex r1 #2): el aviso de arriba puede no estar (un «Entendido» en Ventas lo descuenta y el
 * cobro sigue por revisar). Ventas › Pendientes es de quien tiene `canResolveQuarantine` y su último renglón abre «Operaciones por
 * revisar», con «Marcar resuelta».
 */
private const val DONDE_SE_RESUELVE = "Ventas › Pendientes › «Otras operaciones y revisiones anteriores»"
