package com.avoqado.pos.settings

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.addons.domain.AddonsManager
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.auth.data.SwitchUserResult
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.StoredVenue
import com.avoqado.pos.core.data.local.roleDisplayName
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.PlanTier
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.inventory.waste.presentation.planQueTraeLaMerma
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.pos.data.ActiveCartState
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.settings.domain.PosModeManager
import com.avoqado.pos.timeclock.data.TimeEntryRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class MoreMenuViewModel @Inject constructor(
    private val secureStorage: SecureStorage,
    private val authRepository: AuthRepository,
    val timeEntryRepository: TimeEntryRepository,
    val printerService: PrinterService,
    /** La config de impresión del panel (cache-first): la pantalla de Impresoras enseña sus impresoras. */
    val printConfigRepository: com.avoqado.pos.printing.routing.PrintConfigRepository,
    private val roleManager: RoleManager,
    private val planManager: PlanManager,
    val posModeManager: PosModeManager,
    val addonsManager: AddonsManager,
    val activeCartState: ActiveCartState,
    val screenPinningManager: com.avoqado.pos.settings.domain.ScreenPinningManager,
    val customerDisplayPrefs: com.avoqado.pos.customerdisplay.CustomerDisplayPrefs,
    val customerDisplayState: com.avoqado.pos.customerdisplay.CustomerDisplayState,
    val displayModePrefs: com.avoqado.pos.customerdisplay.DisplayModePrefs,
    val kioskPrefs: com.avoqado.pos.kiosk.domain.KioskPrefs,
    val cashierDisplayGuard: com.avoqado.pos.customerdisplay.CashierDisplayGuard,
    val venueSwitchState: com.avoqado.pos.settings.domain.VenueSwitchState,
    private val paymentSyncService: PaymentSyncService,
    private val syncOutbox: SyncOutbox,
    private val wasteSyncCoordinator: com.avoqado.pos.inventory.waste.data.WasteSyncCoordinator,
    private val bloqueoDeMerma: com.avoqado.pos.inventory.waste.data.BloqueoDeMermaPorPlan,
    private val pendingWasteDao: com.avoqado.pos.inventory.waste.data.PendingWasteDao,
    private val tpvSettingsRepository: com.avoqado.pos.tpvsettings.data.TpvSettingsRepository,
    private val vigilanteDePedidos: com.avoqado.pos.onlineorders.data.VigilanteDePedidosEnLinea,
    private val pedidosEnLineaRepository: com.avoqado.pos.onlineorders.data.OnlineOrdersRepository,
    /** Las llegadas del kiosco guardadas sin red (Modo Autoservicio 0.e): también bloquean el cambio de sucursal. */
    private val pendingReservationDao: com.avoqado.pos.reservations.data.PendingReservationActionDao,
    /** D4: paquetes cobrados por entregar. Default para las pruebas que construyen este ViewModel a mano. */
    private val pendingGrantQueue: com.avoqado.pos.customers.data.PendingGrantQueue? = null,
    /** Retiro con gerente: la cola del cajón también bloquea el cambio de usuario. Default para las pruebas que lo construyen a mano. */
    private val cashDrawerRepository: com.avoqado.pos.cashdrawer.data.CashDrawerRepository? = null,
    /** R5#2: los cobros de la máquina sin subir o en duda frenan el cambio de sucursal. Default para las pruebas que lo construyen a mano. */
    private val cobrosEnMaquinaDao: com.avoqado.pos.maquina.CobroEnMaquinaDao? = null,
    /** hz:52819893:D4: el relevo por PIN olvida los cambios por entregar de las mesas. Default para las pruebas que lo construyen a mano. */
    private val avisosDeCambioDeMesa: com.avoqado.pos.payment.presentation.AvisosDeCambioDeMesa? = null,
    /** hz:ea4f509b:D6 (founder, 7-dic: «Subir primero y luego salir»): lo de reservas se intenta subir antes de contar. */
    private val reservationActionsRetrier: com.avoqado.pos.reservations.data.ReservationActionsRetrier? = null,
) : ViewModel() {

    // MARK: - Pedidos en línea (A3)

    /** Los pedidos por aceptar de ahora: su número es la insignia de la entrada. */
    val pedidosEnLineaPendientes = vigilanteDePedidos.pendientes

    /** Tienda híbrida: folios que esperan pago en caja; se suman a la insignia (`numeroDelMenu`). */
    val foliosPorPagar = vigilanteDePedidos.foliosPorPagar

    /** D661: pagados con tarjeta en línea que esperan que una caja los abra; también se suman a la insignia. */
    val tarjetasPorAbrir = vigilanteDePedidos.tarjetasPorAbrir

    /** «Se prepara al llegar»: guardados que esperan a su clienta; se suman a la insignia (nunca suenan). */
    val alLlegar = vigilanteDePedidos.alLlegar

    /** `pendientes + activos > 0`: con eso la entrada se atiende aunque el plan haya vencido (R14). */
    val hayPedidosEnLineaAbiertos = vigilanteDePedidos.hayPedidosAbiertos

    /** «Ver» del banner pidió abrir la bandeja (el NavGraph ya nos trajo aquí). */
    val bandejaSolicitada = vigilanteDePedidos.bandejaSolicitada
    fun bandejaAtendida() = vigilanteDePedidos.bandejaAtendida()

    /** Rappi 2b: este aparato ya vio pedidos de reparto por cobrar (la lista guardada): la entrada se atiende sin plan (R14). */
    private val _hayRepartoPorCobrarGuardado = MutableStateFlow(false)
    val hayRepartoPorCobrarGuardado: StateFlow<Boolean> = _hayRepartoPorCobrarGuardado

    init {
        viewModelScope.launch {
            _hayRepartoPorCobrarGuardado.value = runCatching { pedidosEnLineaRepository.porCobrarGuardado() }
                .getOrNull()?.pedidos?.isNotEmpty() == true
        }
    }

    /**
     * OCULTA sin `orders:read`; TEASER sin plan, sin pedidos abiertos y sin reparto; ABIERTA en cualquier otro caso. El teaser
     * también abre la pantalla, que descubre con red los pedidos de reparto por cobrar (plan vencido en un aparato sin lista).
     */
    val entradaPedidosEnLinea: com.avoqado.pos.onlineorders.presentation.EntradaPedidosEnLinea
        get() = com.avoqado.pos.onlineorders.presentation.entradaDePedidosEnLinea(
            puedeLeer = roleManager.canReadOnlineOrders,
            tienePlan = planManager.hasFeature("ONLINE_ORDERING"),
            hayPedidosAbiertos = vigilanteDePedidos.hayPedidosAbiertos.value,
            tieneReparto = planManager.hasFeature("DELIVERY_CHANNELS") || hayRepartoPorCobrarGuardado.value,
            hayAlLlegar = vigilanteDePedidos.hayAlLlegar.value,
        )

    val pedidosEnLineaTierLabel: String
        get() = planManager.requiredTierLabel("ONLINE_ORDERING") ?: "Pro"
    val pedidosEnLineaTier: PlanTier?
        get() = planManager.requiredTier("ONLINE_ORDERING")

    /** El plan que trae la merma (INVENTORY_TRACKING), con el nombre que manda el servidor. */
    val mermaTierLabel: String
        get() = planQueTraeLaMerma(planManager)
    val mermaTier: PlanTier?
        get() = planManager.requiredTier("INVENTORY_TRACKING")

    // MARK: - Bloqueo de pantalla con PIN (hz:5e806e4b)

    val bloqueoDePantalla: StateFlow<com.avoqado.pos.bloqueo.AjusteDelBloqueo> = tpvSettingsRepository.bloqueoDePantalla

    val puedeCambiarBloqueo: Boolean
        get() = roleManager.canChangeScreenLock

    /** null = guardado; si no, lo que se le dice a la persona (un 403 con su mensaje). */
    suspend fun guardarBloqueoDePantalla(prendido: Boolean?, minutos: Int?): String? =
        tpvSettingsRepository.guardarBloqueoDePantalla(prendido, minutos)

    /** Cómo se llama este aparato en el panel, para la pantalla «Impresoras y cajón». null = no se sabe. */
    val nombreDeEsteAparato: StateFlow<String?> = tpvSettingsRepository.terminalNavigation
        .map { it.terminalName }
        .stateIn(viewModelScope, SharingStarted.Eagerly, tpvSettingsRepository.terminalNavigation.value.terminalName)

    /**
     * La pantalla del panel donde se editan las impresoras del local, sólo para quien puede editarlas (`printers:manage`,
     * gerente para arriba). Un cajero recibe null y ve «pídele a tu gerente».
     */
    val ligaDeImpresorasDelPanel: String?
        get() = com.avoqado.pos.printing.presentation.ligaDeImpresorasDelPanel(secureStorage.venueSlug, roleManager.canManagePrinters)

    private val _venueName = MutableStateFlow(secureStorage.venueName ?: "Sin establecimiento")
    val venueName: StateFlow<String> = _venueName.asStateFlow()

    private val _venueRole = MutableStateFlow(secureStorage.userRole)
    val venueRole: StateFlow<String?> = _venueRole.asStateFlow()

    // MARK: - Identidad de la sesión
    //
    // Quién inició sesión y con qué rol. El rol va como flujo y el resto como
    // getters a propósito: el rol es POR SUCURSAL — la misma persona puede ser
    // Gerente aquí y Cajero allá, así que tiene que repintarse al cambiar de
    // establecimiento. El nombre y el correo no cambian dentro de una sesión.

    /** Nombre completo del usuario, o null si la sesión no lo guardó. */
    val userDisplayName: String?
        get() = listOfNotNull(secureStorage.userFirstName, secureStorage.userLastName)
            .joinToString(" ")
            .trim()
            .takeIf { it.isNotBlank() }

    /** Correo con el que se inició sesión, o null si no consta. */
    val userEmail: String?
        get() = secureStorage.userEmail?.takeIf { it.isNotBlank() }

    /** Rol legible en español del establecimiento ACTIVO. Null = no consta. */
    val roleLabel: StateFlow<String?> = _venueRole
        .map { roleDisplayName(it) }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            roleDisplayName(secureStorage.userRole),
        )

    private val _isSwitching = MutableStateFlow(false)
    val isSwitching: StateFlow<Boolean> = _isSwitching.asStateFlow()

    private val _sessionGuardMessage = MutableStateFlow<String?>(null)
    val sessionGuardMessage: StateFlow<String?> = _sessionGuardMessage.asStateFlow()

    /** hz:ea4f509b:D6 (P): el aviso de la salida trae «Reintentar» (lo de reservas que no subió). */
    private val _puedeReintentarSalida = MutableStateFlow(false)
    val puedeReintentarSalida: StateFlow<Boolean> = _puedeReintentarSalida.asStateFlow()
    private var salidaPendiente: (() -> Unit)? = null

    fun reintentarSalida() {
        val salida = salidaPendiente ?: return
        clearSessionGuard()
        salida()
    }

    val currentVenueId: String?
        get() = secureStorage.venueId

    val venuesList: List<StoredVenue>
        get() = secureStorage.venuesList

    val hasMultipleVenues: Boolean
        get() = secureStorage.venuesList.size > 1

    /** Para armar los atajos al panel web: sin él no se puede saber a qué negocio llevar. */
    val venueSlug: String?
        get() = secureStorage.venueSlug

    /** La fila «Artículos»: por permiso del negocio, no por puesto (hz:5fad4f26:D3). */
    val canAccessArticles: Boolean
        get() = roleManager.canAccessArticles

    /** Atajos al panel web «sólo para quien administra»: siguen por puesto. */
    val seesAdminPanelLinks: Boolean
        get() = roleManager.seesAdminPanelLinks

    val canAccessReports: Boolean
        get() = roleManager.canAccessReports

    val canManageCashDrawer: Boolean
        get() = roleManager.canManageCashDrawer

    val canAccessKDS: Boolean
        get() = roleManager.canAccessKDS

    /** R5#10: la fila «Máquina de efectivo» de Ajustes (sólo WINDOWS) se abre con el permiso de la SESIÓN, sin PIN de gerente. */
    val puedeConfigurarMaquina: Boolean
        get() = roleManager.canConfigureCashMachine

    /**
     * Effective reservations availability: local toggle AND plan gate, so a
     * stale local toggle can't surface reservation entries (waitlist, mode
     * card) on a plan without RESERVATIONS. Fail-open when plan is unknown.
     */
    val reservationsEnabled: Boolean
        get() = secureStorage.reservationsEnabled && planManager.hasFeature("RESERVATIONS")

    /**
     * Fase 8 — "Mi clase ahora". Permiso estrecho: quien da la clase ve SU clase, no la
     * agenda del negocio. Se pide por nombre exacto, igual que el servidor lo llama.
     */
    val canSeeMyClass: Boolean
        get() = reservationsEnabled && roleManager.hasVenuePermission("class-sessions:read-assigned")

    /** Spec §5: «Registrar merma» se decide por PERMISO, con el nombre exacto del servidor. */
    val canLogWaste: Boolean
        get() = roleManager.canLogWaste

    /** Las sucursales donde el servidor dijo que la merma no está en el plan. */
    val mermaBloqueada: StateFlow<Set<String>>
        get() = bloqueoDeMerma.venues

    /**
     * 🔴 Spec §5: cada vez que se abre «Más» con red, el bloqueo de plan se le vuelve a preguntar al
     * servidor. Sólo si hay uno: no cuesta una petición cada vez que alguien abre el menú.
     */
    fun revalidarMerma() {
        val venueId = secureStorage.venueId ?: return
        if (!canLogWaste || !bloqueoDeMerma.estaBloqueado(venueId)) return
        viewModelScope.launch { bloqueoDeMerma.revalidar(venueId) }
    }

    private val _mermasPorSubir = MutableStateFlow(0)

    /** Lo que la persona ve en «Mermas por subir» y todavía espera algo. Con 0, la entrada no aparece. */
    val mermasPorSubir: StateFlow<Int> = _mermasPorSubir.asStateFlow()
    private var cuentaDeMermas: kotlinx.coroutines.Job? = null

    /** Sigue la cola de la sucursal ACTIVA; se vuelve a llamar si la sucursal cambia. */
    fun seguirMermasPorSubir() {
        val venueId = secureStorage.venueId ?: return
        cuentaDeMermas?.cancel()
        cuentaDeMermas = viewModelScope.launch {
            pendingWasteDao.delVenue(venueId).collect { filas ->
                _mermasPorSubir.value = com.avoqado.pos.inventory.waste.presentation.porSubir(
                    com.avoqado.pos.inventory.waste.presentation.mermasVisibles(
                        filas, secureStorage.userId, roleManager.veMermasDeTodos,
                    ),
                )
            }
        }
    }

    /** True → show the Pro tier badge on the "Activar reservas" entry (visible teaser). */
    val reservationsRequireUpgrade: Boolean
        get() = planManager.requiresUpgrade("RESERVATIONS")

    /** Tier label required for reservations ("Pro") for badges/upsell copy. */
    val reservationsTierLabel: String
        get() = planManager.requiredTierLabel("RESERVATIONS") ?: "Pro"
    val reservationsTier: PlanTier?
        get() = planManager.requiredTier("RESERVATIONS")



    /** hz:ea4f509b:D6 (Codex r4 #9): un segundo toque mientras sube lo de reservas no arranca otro cambio. */
    private var cambio: kotlinx.coroutines.Job? = null

    fun switchVenue(venue: StoredVenue, onSwitched: () -> Unit = {}) {
        if (venue.id == secureStorage.venueId) return
        if (cambio?.isActive == true) return
        cambio = viewModelScope.launch {
            val currentVenueId = secureStorage.venueId
            // hz:ea4f509b:D6 (founder, 7-dic: «Subir primero y luego salir»): lo de reservas se manda antes de contar.
            val subida = subirLoDeReservas(currentVenueId)
            val filasDeReservas = pendingReservationDao.all()
            // D52: sólo frena lo de la sucursal que se deja: lo de otra ya espera a la suya, y cambiar hacia ella es la salida.
            val blocking = (currentVenueId?.let { paymentSyncService.bloqueantesDeLaSucursal(it) } ?: paymentSyncService.blockingWorkCount()) +
                (currentVenueId?.let { syncOutbox.blockingWorkCount(it) } ?: 0) +
                secureStorage.areaTicketRecoveryCount(currentVenueId) +
                // Cada llegada guarda su sucursal y sólo se manda con esa sucursal activa: cambiar la dejaría esperando.
                com.avoqado.pos.kiosk.data.KioskTap.pendingFor(
                    filasDeReservas,
                    currentVenueId,
                    com.avoqado.pos.reservations.data.ReservationRepository.MAX_ATTEMPTS,
                ) +
                // hz:ea4f509b:D6: un cambio de reserva del personal no guarda su sucursal y sale con la activa: cambiar lo mandaría a otra.
                com.avoqado.pos.reservations.data.ReservationRepository.pendientesDelPersonal(filasDeReservas) +
                // D4: un paquete cobrado sólo se entrega con SU sucursal activa.
                (pendingGrantQueue?.bloqueantes(currentVenueId) ?: 0) +
                // Retiro con gerente (H6): la cola del cajón sólo se manda con SU sucursal activa; cambiar dejaría el retiro atrás y,
                // tras un cambio de persona, saldría a nombre de otra.
                (currentVenueId?.let { cashDrawerRepository?.movimientosSinSubir(it) } ?: 0) +
                // R5#2: un cobro de la máquina sube con SU sucursal y la credencial de esta PC; cambiar lo dejaría atrás.
                (currentVenueId?.let { cobrosEnMaquinaDao?.pendientes(it) } ?: 0)
            // D34: lo rechazado frena igual, pero el texto dice qué hacer según quién puede resolverlo.
            val rechazadas = if (blocking > 0) {
                com.avoqado.pos.auth.presentation.rechazadasPorRevisar(paymentSyncService, syncOutbox, pendingGrantQueue, currentVenueId)
            } else {
                null
            }
            val conRechazo = rechazadas?.coerceAtMost(blocking) ?: 0
            if (conRechazo > 0) {
                _sessionGuardMessage.value = com.avoqado.pos.auth.presentation.textoDelFrenoConRechazos(
                    blocking, conRechazo, roleManager.canResolveQuarantine, "cambiar de establecimiento",
                )
                return@launch
            }
            val deReservas = com.avoqado.pos.kiosk.data.KioskTap.pendingFor(
                filasDeReservas, currentVenueId, com.avoqado.pos.reservations.data.ReservationRepository.MAX_ATTEMPTS,
            ) + com.avoqado.pos.reservations.data.ReservationRepository.pendientesDelPersonal(filasDeReservas)
            if (blocking > 0 && deReservas > 0) {
                salidaPendiente = { switchVenue(venue, onSwitched) }
                _puedeReintentarSalida.value = true
                _sessionGuardMessage.value = com.avoqado.pos.auth.presentation.textoDelFrenoDeReservas(
                    blocking, deReservas.coerceAtMost(blocking), subida, "cambiar de establecimiento",
                )
                return@launch
            }
            if (blocking > 0) {
                _sessionGuardMessage.value = if (blocking == 1) {
                    "Hay 1 operación offline pendiente o en conciliación. Resuélvela antes de cambiar de establecimiento."
                } else {
                    "Hay $blocking operaciones offline pendientes o en conciliación. Resuélvelas antes de cambiar de establecimiento."
                }
                return@launch
            }

            _isSwitching.value = true
            // Loader GLOBAL (sobrevive al rebuild del NavHost que detona el cambio).
            venueSwitchState.begin("Cambiando a ${venue.name}…")
            try {
                authRepository.switchVenue(venue)

                _venueName.value = venue.name
                _venueRole.value = venue.role

                // Reload per-venue settings for the new venue
                posModeManager.reloadForCurrentVenue()
                addonsManager.reloadForCurrentVenue()

                Log.d("🔄", "✅ Venue switch complete: ${venue.name}")
                // Notify so AppState.visibleTabs recomputes against the new role.
                onSwitched()
            } catch (e: Exception) {
                Log.e("🔄", "❌ Venue switch error: ${e.message}")
            } finally {
                _isSwitching.value = false
                venueSwitchState.end()
            }
        }
    }

    fun clearSessionGuard() {
        _sessionGuardMessage.value = null
        _puedeReintentarSalida.value = false
        salidaPendiente = null
    }

    /** Igual que en `AppState.onLogout`: si hay cambios de reservas, se suben primero. */
    private suspend fun subirLoDeReservas(venueId: String?): com.avoqado.pos.reservations.data.ReservationActionsRetrier.Salida {
        val filas = pendingReservationDao.all()
        val hay = com.avoqado.pos.kiosk.data.KioskTap.pendingFor(
            filas, venueId, com.avoqado.pos.reservations.data.ReservationRepository.MAX_ATTEMPTS,
        ) + com.avoqado.pos.reservations.data.ReservationRepository.pendientesDelPersonal(filas)
        if (hay == 0) return com.avoqado.pos.reservations.data.ReservationActionsRetrier.Salida.TERMINO
        val retrier = reservationActionsRetrier ?: return com.avoqado.pos.reservations.data.ReservationActionsRetrier.Salida.SIN_RED
        venueSwitchState.begin("Subiendo cambios de reservas…")
        return try { retrier.subirAntesDeSalir() } finally { venueSwitchState.end() }
    }
    /**
     * Cambiar de usuario con PIN, sin cerrar sesión.
     *
     * Devuelve el resultado tal cual para que la hoja pinte el error INLINE: alguien que teclea
     * mal su PIN no merece una pantalla de error — va a volver a teclear.
     *
     * 🔴 Con trabajo offline SIN ENVIAR NO se cambia: el servidor rechaza una venta cuyo autor no
     * coincide con la sesión (`ACTOR_MISMATCH`), así que relevar con cosas en la cola las dejaría
     * trabadas y sin dueño.
     *
     * Lo rechazado («Operaciones por revisar») NO frena (D28): no vuelve a salir solo, y sólo un
     * gerente lo resuelve EN la sesión abierta, así que frenarlo dejaba al mesero sin poder dejarlo
     * entrar. Su reintento manda al autor original. Cerrar sesión y cambiar de sucursal sí lo cuentan.
     */
    suspend fun switchUser(pin: String): SwitchUserResult {
        val blocking = sinEnviarParaElRelevo(paymentSyncService, syncOutbox, secureStorage, cashDrawerRepository, reservationActionsRetrier)
        if (blocking > 0) {
            return SwitchUserResult.Error(
                if (blocking == 1) {
                    "Hay 1 operación sin enviar. Espera a que se sincronice antes de cambiar de usuario."
                } else {
                    "Hay $blocking operaciones sin enviar. Espera a que se sincronicen antes de cambiar de usuario."
                },
            )
        }

        // Spec §5: la merma sube con la sesión de quien la capturó. El relevo mata el token de la
        // persona que sale, así que lo suyo se intenta subir ANTES, con un plazo corto; lo que no
        // alcance se queda con su dueño. No bloquea el cambio (a diferencia de las ventas).
        wasteSyncCoordinator.vaciarAntesDeCerrarSesion(secureStorage.userId)
        val result = authRepository.switchUser(pin)
        if (result is SwitchUserResult.Success) {
            _venueRole.value = result.role ?: _venueRole.value
            alEntrarConPin(posModeManager, addonsManager, avisosDeCambioDeMesa)
            Log.d("🔐", "✅ Cambio de usuario completo: ${result.firstName} (${result.role})")
        }
        return result
    }

}

/**
 * El contador de «Cambiar usuario» de hoy: lo que frena relevar a otra persona por PIN. Lo usan Más y el candado de la pantalla
 * (`bloqueo/FuenteRealDelCandado`), con el MISMO código.
 * D53: los cobros que esperan a una persona («Ya pagó de otra forma» a medias) no frenan: no salen solos y el gerente entra a resolverlos.
 */
internal suspend fun sinEnviarParaElRelevo(
    pagos: PaymentSyncService,
    cola: SyncOutbox,
    almacen: SecureStorage,
    cajon: com.avoqado.pos.cashdrawer.data.CashDrawerRepository?,
    // hz:ea4f509b:D6 (Codex r5 #11): mientras sigue la subida que lanzó «Cerrar sesión» o «Cambiar sucursal», lo de reservas saldría
    // con la sesión de quien entra.
    reservas: com.avoqado.pos.reservations.data.ReservationActionsRetrier? = null,
): Int {
    val venueId = almacen.venueId
    return pagos.sinEnviarParaElRelevo() + (reservas?.frenoDelRelevo() ?: 0) +
        (venueId?.let { cola.sinEnviarCount(it) } ?: 0) +
        almacen.areaTicketRecoveryCount(venueId) +
        // Codex r3 #12: el replay del cajón usa la sesión vigente; con un retiro sin subir, saldría a nombre de quien entra.
        (venueId?.let { cajon?.movimientosSinSubir(it) } ?: 0)
}

/** Lo que hace la app cuando entra otra persona con su PIN (Más y el candado de la pantalla), con el MISMO código. */
internal fun alEntrarConPin(
    modo: PosModeManager,
    complementos: AddonsManager,
    avisos: com.avoqado.pos.payment.presentation.AvisosDeCambioDeMesa?,
) {
    // Lo mismo que hace `switchVenue`: sin recargar estos dos, la app seguiría pintando el modo y los complementos con los que entró
    // la persona anterior.
    modo.reloadForCurrentVenue()
    complementos.reloadForCurrentVenue()
    // hz:52819893:D4 (Codex d3-d4 #7): el cambio que la persona anterior ya entregó no se le pide a quien entra.
    avisos?.vaciar()
}
