package com.avoqado.pos.navigation

import android.app.Activity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.runtime.key
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.windowsizeclass.WindowSizeClass
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.saveable.rememberSaveable
import com.avoqado.pos.designsystem.components.anilloDeFoco
import com.avoqado.pos.giftcards.presentation.AvisoDeSaldo
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import com.avoqado.pos.core.util.findActivity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.avoqado.pos.auth.presentation.AppState
import com.avoqado.pos.auth.presentation.LandingScreen
import com.avoqado.pos.bloqueo.LocalCandado
import com.avoqado.pos.bloqueo.OirElTecladoDePantalla
import com.avoqado.pos.bloqueo.cuentaComoUso
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.designsystem.components.ConnectivityBanner
import com.avoqado.pos.designsystem.components.PantallaPrendida
import com.avoqado.pos.designsystem.components.AvoqadoBrandLoader
import com.avoqado.pos.announcements.presentation.AnnouncementGate
import com.avoqado.pos.areatickets.presentation.LocalPapelDelAparato
import com.avoqado.pos.areatickets.presentation.PapelDelAparatoGate
import com.avoqado.pos.areatickets.presentation.PapelDelAparatoGateViewModel
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.inventory.presentation.InventoryScreen
import com.avoqado.pos.notifications.presentation.NotificationsScreen
import com.avoqado.pos.pos.presentation.checkout.CheckoutScreen
import com.avoqado.pos.reservations.data.model.nombreDeQuienReserva
import com.avoqado.pos.reservations.presentation.list.ReservationsListScreen
import com.avoqado.pos.settings.CambiarUsuario
import com.avoqado.pos.settings.MoreMenuScreen
import com.avoqado.pos.settings.initialsFor
import com.avoqado.pos.timeclock.data.TimeEntryRepository
import com.avoqado.pos.timeclock.presentation.TimeClockSheet
import com.avoqado.pos.transactions.presentation.TransactionsScreen
import com.avoqado.pos.transactions.presentation.TransactionsViewModel
import com.avoqado.pos.transactions.presentation.exchange.ExchangeScreen
import com.avoqado.pos.transactions.presentation.exchange.ExchangeViewModel
import dagger.hilt.android.EntryPointAccessors
import java.time.format.DateTimeFormatter
import com.avoqado.pos.designsystem.components.TecladoDelGerente

// MARK: - Hilt entry point for singleton dependencies needed in NavGraph composables
@dagger.hilt.EntryPoint
@dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
interface FormatterEntryPoint {
    fun formatter(): VenueDateTimeFormatter
    fun errorNotifier(): com.avoqado.pos.core.data.network.ErrorNotifier
    fun managerOverrideCoordinator(): com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
    fun solicitudesDeTarjetas(): com.avoqado.pos.giftcards.data.SolicitudesDeTarjetaStore
    fun resolutorDeTarjetas(): com.avoqado.pos.giftcards.data.ResolutorDeSolicitudesDeTarjeta
    fun secureStorage(): com.avoqado.pos.core.data.local.SecureStorage
    fun toquesEnLaCaja(): com.avoqado.pos.reservations.data.ToquesEnLaCaja
    fun vigilanteDePedidosEnLinea(): com.avoqado.pos.onlineorders.data.VigilanteDePedidosEnLinea
    fun vigilanteDeReparto(): com.avoqado.pos.kds.data.VigilanteDeReparto
    fun vigilanteDeAvisos(): com.avoqado.pos.notifications.data.VigilanteDeAvisos
    fun avisosDelPersonal(): com.avoqado.pos.notifications.data.NotificationsRepository
    fun impresionDePedidoEnLinea(): com.avoqado.pos.onlineorders.data.ImpresionDePedidoEnLinea
    /** Bloqueo de pantalla con PIN (hz:5e806e4b). */
    fun candadoDePantalla(): com.avoqado.pos.bloqueo.CandadoDePantalla
    /** El lector de códigos: la ventana del candado de ANDROID le pasa sus teclas para descartar la pistola. */
    fun lectorHidBus(): com.avoqado.pos.pos.data.LectorHidBus
    fun pantallaDelCliente(): com.avoqado.pos.customerdisplay.CustomerDisplayState
    fun papelDeApertura(): com.avoqado.pos.cashdrawer.data.PapelDeApertura
}

@Composable
fun AvoqadoNavGraph(
    windowSizeClass: WindowSizeClass,
    appState: AppState = hiltViewModel(),
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var reservationObservationRevision by remember { mutableStateOf(0) }
    DisposableEffect(lifecycle, appState) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) { appState.refreshPaidAccess();reservationObservationRevision++ }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val isLoggedIn by appState.isLoggedIn.collectAsState()
    val pendingPaymentCount by appState.pendingPaymentCount.collectAsState()
    val showOfflineBanner by appState.showOfflineBanner.collectAsState()
    val offlinePendingCount by appState.offlinePendingCount.collectAsState()
    val avisoDeCobrosRetenidos by appState.avisoDeCobrosRetenidos.collectAsState()
    val avisoDeCocinaSinRed by appState.avisoDeCocinaSinRed.collectAsState()
    val avisoDeRacha by appState.avisoDeRacha.collectAsState()
    val avisoDePantallas by appState.avisoDePantallas.collectAsState()
    val reconciliationCount by appState.reconciliationCount.collectAsState()
    var reservationIssueCount:Int? by remember { mutableStateOf(null) }
    LaunchedEffect(appState,reservationObservationRevision) {
        reservationIssueCount=null
        com.avoqado.pos.sync.presentation.collectSalesNoticeReservations(appState.reservationQuarantinedCount) { reservationIssueCount=it }
    }
    val q15HistoryUnavailable by appState.q15HistoryUnavailable.collectAsState()
    val sessionGuardMessage by appState.sessionGuardMessage.collectAsState()
    val avisoAlCambiarDePersona by appState.avisoAlCambiarDePersona.collectAsState()
    val visibleTabs by appState.visibleTabs.collectAsState()
    val mainNavigation by appState.mainNavigation.collectAsState()
    val isSwitchingContext by appState.venueSwitchState.isSwitching.collectAsState()
    val switchMessage by appState.venueSwitchState.message.collectAsState()
    val pestanas = pestanasAbiertas(mainNavigation.contentKey.takeIf { isLoggedIn }, appState::loQueHabia)
    val isTablet = windowSizeClass.widthSizeClass >= WindowWidthSizeClass.Medium
    // D3: el papel del aparato en los vales. Vive aquí, arriba del NavHost: «Más» abre su hoja y guardar rehace la navegación.
    val papelDelAparato: PapelDelAparatoGateViewModel = hiltViewModel()
    val consultaDelPapel by appState.consultaDelPapel.collectAsState()

    // Bloqueo de pantalla con PIN (hz:5e806e4b): vigila siempre (sin sesión se quita solo) y cuenta los toques y las teclas de la ventana
    // del POS como uso. El candado es una ventana propia (`VentanaDelCandado`), encima de ésta.
    val contextoDelCandado = LocalContext.current
    val candado = remember {
        EntryPointAccessors.fromApplication(contextoDelCandado.applicationContext, FormatterEntryPoint::class.java).candadoDePantalla()
    }
    LaunchedEffect(candado) { candado.arrancar() }
    val estadoDelCandado by candado.estado.collectAsState()

    // hz:a5bfc2b4:D1: con un pedido de salida de hoy esperando, el aparato que lo va a imprimir no se duerme, esté donde esté la cajera.
    val vigilanteDePedidos = remember {
        EntryPointAccessors.fromApplication(contextoDelCandado.applicationContext, FormatterEntryPoint::class.java).vigilanteDePedidosEnLinea()
    }
    val noSeDuerme by vigilanteDePedidos.noSeDuerme.collectAsState()
    // La misma franja de «no salió», para la caja bloqueada.
    val impresionDePedidos = remember {
        EntryPointAccessors.fromApplication(contextoDelCandado.applicationContext, FormatterEntryPoint::class.java).impresionDePedidoEnLinea()
    }
    val comandasIncompletas by impresionDePedidos.incompletas.collectAsState()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .cuentaComoUso(candado),
    ) {
        if (isLoggedIn) {
            if (noSeDuerme) PantallaPrendida()
            CompositionLocalProvider(LocalPapelDelAparato provides papelDelAparato, LocalCandado provides candado) { OirElTecladoDePantalla(candado) {
                // 🔴 Cambiar de sucursal o de modo RECREA todo (como Square): la
                // llave incluye venueId + modo, así que el NavHost y cada pantalla
                // montan de cero y recargan datos del contexto NUEVO. Antes las
                // pantallas ya montadas seguían con los datos del venue anterior.
                ConSusPestanas(pestanas, mainNavigation.contentKey) {
                    val payLaterReviewCount by appState.payLaterReviewCount.collectAsState(initial = 0)
                    MainScaffold(
                        isTablet = isTablet,
                        onLogout = { appState.onLogout() },
                        timeEntryRepository = appState.timeEntryRepository,
                        visibleTabs = visibleTabs,
                        initialTab = mainNavigation.startTab,
                        roleManager = appState.roleManager,
                        pendingPaymentCount = pendingPaymentCount,
                        showOfflineBanner = showOfflineBanner,
                        offlinePendingCount = offlinePendingCount,
                        avisoDeCobrosRetenidos = avisoDeCobrosRetenidos,
                        avisoDeCocinaSinRed = avisoDeCocinaSinRed,
                        avisoDeRacha = avisoDeRacha,
                        avisoDePantallas = avisoDePantallas,
                        syncIssueCount = reconciliationCount,
                        payLaterReviewCount = payLaterReviewCount,
                        reservationIssueCount = reservationIssueCount,
                        q15HistoryUnavailable = q15HistoryUnavailable,
                        onTabsShouldRefresh = { appState.refreshTabsSiCambio() },
                        anotarCarritoDeCobrar = appState::anotarCarritoDeCobrar,
                        soltarCarritoDeCobrar = appState::soltarCarritoDeCobrar,
                        motivoParaNoCambiarUsuario = appState::motivoParaNoCambiarUsuario,
                        hayVentaEnCobrar = appState::hayVentaEnCobrar,
                    )
                }
            } }
        } else {
            LandingScreen(
                onLoginSuccess = { appState.onLoginSuccess() },
            )
        }

        // Anuncio de plataforma que Avoqado marcó para interrumpir. Vive aquí, arriba del
        // NavHost, para que salga una sola vez al entrar y no en cada pantalla. Si no hay
        // nada que mostrar, o si la consulta falla, no pinta nada: un anuncio jamás puede
        // estorbar para cobrar.
        AnnouncementGate()

        // D3: «¿Qué hará este aparato?» la primera vez que un aparato que se dio de alta solo entra con red a un negocio
        // con vales. Nunca detiene una venta.
        if (isLoggedIn) {
            PapelDelAparatoGate(
                viewModel = papelDelAparato,
                consulta = consultaDelPapel,
                onGuardado = appState::alCambiarElPapel,
            )
        }

        // Loader global del cambio de contexto — vive ARRIBA del NavHost para
        // sobrevivir al rebuild que el propio cambio detona.
        if (isSwitchingContext) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.55f))
                    .pointerInput(Unit) { detectTapGestures { } },
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.xl),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    tonalElevation = 8.dp,
                    shadowElevation = 8.dp,
                ) {
                    Column(
                        modifier = Modifier.padding(AvoqadoTheme.spacing.xxl),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        AvoqadoBrandLoader(size = 72.dp)
                        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
                        Text(
                            text = switchMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }

        // Bloqueo de pantalla (hz:5e806e4b): la ventana del candado y, en un arranque en frío armado, la pantalla de arranque hasta saber
        // si todo es reposo.
        if (isLoggedIn && estadoDelCandado.tapada) {
            val secureStorageDelCandado = remember {
                EntryPointAccessors.fromApplication(contextoDelCandado.applicationContext, FormatterEntryPoint::class.java).secureStorage()
            }
            // La ventana del candado también la pide: es opaca, tapa a la de la caja y ANDROID sólo obedece a la que se ve.
            com.avoqado.pos.bloqueo.VentanaDelCandado {
                if (noSeDuerme) PantallaPrendida()
                com.avoqado.pos.bloqueo.PantallaDelCandado(
                    estado = estadoDelCandado,
                    encabezado = listOfNotNull("Pantalla bloqueada", secureStorageDelCandado.venueDisplayName).joinToString(" · "),
                    // «Cerrar sesión» del candado hace lo mismo que el de Más, con sus frenos y avisos aquí, visibles.
                    avisoDeSesion = sessionGuardMessage,
                    onEntrar = { pin, dedo ->
                        // Entró otra persona: el MISMO refresco de pestañas que «Cambiar usuario».
                        if (candado.destapar(pin, dedo) == com.avoqado.pos.bloqueo.ResultadoDelDestape.ENTRO_OTRA_PERSONA) {
                            appState.refreshTabs()
                        }
                    },
                    onCerrarSesion = { appState.onLogout() },
                    onCerrarAviso = appState::clearSessionGuard,
                    // hz:45c542ef:D1: el dedo de la sucursal de la sesión (la de antes de un relevo).
                    venueId = secureStorageDelCandado.venueId,
                    avisoDeComanda = com.avoqado.pos.onlineorders.presentation.textoDeLasComandasIncompletas(
                        comandasIncompletas.filter(impresionDePedidos::esDeAqui),
                    ),
                )
            }
        }
        if (isLoggedIn && estadoDelCandado.cubriendoArranque) {
            com.avoqado.pos.designsystem.components.AvoqadoLaunchSplash()
        }

        // hz:e218a244:D1: la venta a medias de la persona anterior quedó en «Carritos guardados» (o no se pudo guardar, y por qué).
        avisoAlCambiarDePersona?.takeIf { isLoggedIn && !estadoDelCandado.tapada }?.let { aviso ->
            com.avoqado.pos.designsystem.components.AvoqadoDialog(
                title = "Venta a medias",
                description = aviso,
                onDismiss = appState::cerrarAvisoAlCambiarDePersona,
                actionButton = {
                    com.avoqado.pos.designsystem.components.PrimaryButton(
                        text = "Entendido",
                        onClick = appState::cerrarAvisoAlCambiarDePersona,
                        fullWidth = true,
                    )
                },
            ) {}
        }
        sessionGuardMessage?.takeIf { !(isLoggedIn && estadoDelCandado.tapada) }?.let { message ->
            com.avoqado.pos.designsystem.components.AvoqadoDialog(
                title = appState.tituloDelAviso(message),
                description = message,
                onDismiss = appState::clearSessionGuard,
                dismissOnClickOutside = false,
                actionButton = {
                    com.avoqado.pos.designsystem.components.PrimaryButton(
                        text = "Entendido",
                        onClick = appState::clearSessionGuard,
                        fullWidth = true,
                    )
                },
            ) {}
        }
    }
}

@Composable
private fun MainScaffold(
    isTablet: Boolean,
    onLogout: () -> Unit,
    timeEntryRepository: TimeEntryRepository,
    visibleTabs: List<MainTab>,
    initialTab: MainTab,
    roleManager: RoleManager,
    pendingPaymentCount: Int = 0,
    showOfflineBanner: Boolean = false,
    offlinePendingCount: Int = 0,
    /** Ver `AppState.avisoDeCobrosRetenidos`: la espera de la caja se DICE (P2-4). */
    avisoDeCobrosRetenidos: String? = null,
    /** Ver `AppState.avisoDeCocinaSinRed`: sin red, lo «sólo pantalla» sale en papel y se DICE (KDS 3.4). */
    avisoDeCocinaSinRed: String? = null,
    /** Ver `AppState.avisoDeRacha`: tras 3 entregas sin acuse, la pantalla que no se alcanza se DICE, con o sin red (KDS 3.5). */
    avisoDeRacha: String? = null,
    /** Ver `AppState.avisoDePantallas`: la pantalla de cocina que el servidor no ve conectada se DICE, sólo con red (D6 de Flautas). */
    avisoDePantallas: String? = null,
    syncIssueCount: Int = 0,
    payLaterReviewCount: Int = 0,
    reservationIssueCount: Int? = null,
    q15HistoryUnavailable:Boolean=false,
    onTabsShouldRefresh: () -> Unit = {},
    /** hz:e218a244:D1: la pestaña «Cobrar» anota su carrito para que se guarde si entra otra persona; al desmontarse lo suelta. */
    anotarCarritoDeCobrar: (Any, () -> String?, () -> String?, () -> Boolean) -> Unit = { _, _, _, _ -> },
    hayVentaEnCobrar: () -> Boolean, // sin valor por defecto a propósito: olvidarlo borraría la venta (hz:d4b40380:D1)
    soltarCarritoDeCobrar: (Any?) -> Unit = {},
    motivoParaNoCambiarUsuario: () -> String? = { null },
) {
    // Status bar icons: follow theme (light icons on dark, dark icons on light)
    val view = LocalView.current
    val isDark = com.avoqado.pos.designsystem.theme.LocalEsOscuro.current
    SideEffect {
        val window = (view.context as Activity).window
        WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !isDark
    }

    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination
    // El cobro se abre en un Dialog que NO cubre la pantalla completa: sin esto
    // el tab bar asomaba por debajo y era tocable a media transacción.
    val isPaying by com.avoqado.pos.payment.domain.PaymentOverlayState.isPaying.collectAsState()
    val cobroDeCobrarAbierto by com.avoqado.pos.bloqueo.PantallaDelPos.cobroAbierto.collectAsState()
    // Session invalidation clears RoleManager's storage before AppState can
    // remove this scaffold. Capture permissions once so visible tabs, start
    // route and allowed tabs cannot describe different instants mid-frame.
    val graphSnapshot = resolveMainGraphSnapshot(
        visibleTabs = visibleTabs,
        initialTab = initialTab,
        access = MainGraphAccess(
            canAccessPOS = roleManager.canAccessPOS,
            canAccessInventory = roleManager.canAccessInventory,
            canAccessTransactions = roleManager.canAccessTransactions,
        ),
    )
    val graphVisibleTabs = graphSnapshot.visibleTabs
    val allowedTabs = graphSnapshot.allowedTabs
    var carritoVivo by remember { mutableStateOf<com.avoqado.pos.pos.presentation.cart.CartViewModel?>(null) }
    // hz:d4b40380:D1: los permisos y el plan llegan solos, a media venta. El permiso decide qué pestañas se ven, nunca qué rutas existen, y
    // el inicio espera a que «Cobrar» quede sin venta: con otro número de rutas u otro inicio, Navigation vacía la pila y borra el carrito.
    val startTab = inicioSinBorrarLaVenta(graphSnapshot.startTab, permitida = { it in allowedTabs }, hayVenta = hayVentaEnCobrar)
    // A cuál vuelve «atrás»: si quitaron de la barra la de inicio («Calendario»), a la que hoy sería la de inicio (hz:d3f49dab:D1).
    val pestanaDeRegreso = if (startTab in graphVisibleTabs) startTab else graphSnapshot.startTab

    // Bloqueo de pantalla (hz:5e806e4b): reposo empieza en la raíz de cualquier pestaña que se puede abrir, también la que acaba de salir de
    // la barra con ella abierta: el dueño quitó «Calendario» en el panel y la agenda seguía a la vista sin pedir el PIN (hz:d3f49dab:D1).
    val enRaizDePestana = allowedTabs.any { it.route == currentDestination?.route }
    // El destino ya está compuesto (con lo que se restauró dentro) cuando `currentDestination` deja de ser null: hasta entonces la ruta
    // del arranque en frío no se conoce (Codex bloqueo r1 #3).
    val rutaConocida = currentDestination != null
    LaunchedEffect(enRaizDePestana, rutaConocida) {
        com.avoqado.pos.bloqueo.PantallaDelPos.enRaiz.value = enRaizDePestana
        if (rutaConocida) com.avoqado.pos.bloqueo.PantallaDelPos.rutaConocida.value = true
    }
    DisposableEffect(Unit) { onDispose { com.avoqado.pos.bloqueo.PantallaDelPos.enRaiz.value = false } }
    val tapada by com.avoqado.pos.bloqueo.PantallaDelPos.tapada.collectAsState()
    // Los avisos con dinero que se abren solos esperan con la caja tapada y mientras el arranque decide (hz:5e806e4b, hz:d1835da2:D1).
    val avisosEsperan by com.avoqado.pos.bloqueo.PantallaDelPos.avisosEsperan.collectAsState()

    var ultimaPestana by remember { mutableStateOf(startTab) }
    // Se anota al IR, no sólo al llegar: volver a una pestaña puede restaurar encima una pantalla que no es pestaña (la cita que
    // se abrió desde «Calendario») y la barra se quedaba marcando la anterior.
    fun navigateToTab(tab: MainTab, aSuRaiz: Boolean = false) {
        // Guardando un alta no se navega, y tampoco se anota: la barra marcaría una pestaña a la que no se fue (hz:94a235df:D4).
        if (com.avoqado.pos.bloqueo.PantallaDelPos.guardandoAlta.value) return
        // Con el cobro de una mesa a la vista no se navega, y tampoco se anota: la barra marcaría una pestaña a la que no se fue (hz:d4b40380:D3).
        if (com.avoqado.pos.payment.domain.PaymentOverlayState.isPaying.value) return
        ultimaPestana = tab
        navController.irAPestana(tab.route, aSuRaiz)
    }

    // D3 (Codex final #2): tras guardar el papel del aparato se va a SU pestaña de inicio, también si la llave no cambió
    // (sólo otra área, o el mismo papel). Se consume una vez: girar la pantalla no vuelve a moverla.
    val papelDelAparato = LocalPapelDelAparato.current
    if (papelDelAparato?.irAlInicio?.collectAsState()?.value == true) {
        LaunchedEffect(Unit) {
            navigateToTab(graphSnapshot.startTab)
            papelDelAparato?.yaFueAlInicio()
        }
    }

    // Cuarentena de sincronización: hoja de resolución de rechazos.
    var showQuarantineSheet by remember { mutableStateOf(false) }
    var pendingSalesRequest by remember { mutableStateOf(0) }
    var pendingCourtesyId by remember { mutableStateOf<String?>(null) }
    val salesNotices:com.avoqado.pos.sync.presentation.SalesNoticesViewModel=hiltViewModel()
    val courtesyOnline by salesNotices.courtesyOnline.collectAsState()
    val salesSummary by salesNotices.summary.collectAsState()
    val globalPendingSalesCount by salesNotices.globalPendingCount.collectAsState()
    LaunchedEffect(salesNotices) { salesNotices.observeAlertChanges() }
    LaunchedEffect(salesNotices) { salesNotices.observeContextChanges() }
    androidx.lifecycle.compose.LifecycleResumeEffect(salesNotices) { salesNotices.refreshAlertSummary();onPauseOrDispose { } }
    val pendingSalesCount=if(salesNotices.canRead) globalPendingSalesCount else 0
    val salesBannerCount=com.avoqado.pos.sync.presentation.salesNoticeBannerCount(
        salesSummary,reservationIssueCount,syncIssueCount,payLaterReviewCount)
    val salesBannerApplied=com.avoqado.pos.sync.presentation.salesNoticeBannerApplied(salesSummary,reservationIssueCount)
    // Durante un cobro no se va a «Ventas» ([irAPestana]): la franja abre la hoja ahí mismo, como a quien no entra a «Ventas» (hz:d4b40380:D3).
    val abreVentas=salesNotices.opensPendingSales && !isPaying
    val salesOutside=com.avoqado.pos.sync.presentation.salesNoticeOutsideSales(salesSummary,reservationIssueCount,payLaterReviewCount)
    val salesBannerActionLabel=com.avoqado.pos.sync.presentation.salesNoticeBannerActionLabel(
        abreVentas,salesOutside)
    if (showQuarantineSheet) {
        com.avoqado.pos.sync.presentation.QuarantineSheet(
            onDismissSheet={ showQuarantineSheet=false },courtesyReviewOnline=courtesyOnline,courtesyCanPreview=salesNotices.canPreviewCourtesy,
            onReviewCourtesy=if(abreVentas && MainTab.TRANSACTIONS in allowedTabs) ({ id:String ->
                showQuarantineSheet=false;pendingCourtesyId=id;pendingSalesRequest++;navigateToTab(MainTab.TRANSACTIONS)
            }) else null,
        )
    }

    val context = LocalContext.current
    val entryPoint = remember {
        EntryPointAccessors.fromApplication(
            context.applicationContext,
            FormatterEntryPoint::class.java,
        )
    }
    val formatter = remember { entryPoint.formatter() }
    val pantallaDelCliente = remember { entryPoint.pantallaDelCliente() }
    // hz:2eb4740a:D8. Por la ruta y no por el ciclo de vida de la pantalla: al cambiar de pestaña las dos conviven ~700 ms.
    LaunchedEffect(currentDestination?.route, carritoVivo) {
        val ruta = currentDestination?.route ?: return@LaunchedEffect
        pantallaDelCliente.atiendeMesas(esDeMesas(ruta))
        if (ruta == MainTab.CHECKOUT.route) carritoVivo?.alVolverACobrar()
    }
    val solicitudesDeTarjetas = remember { entryPoint.solicitudesDeTarjetas() }
    val resolutorDeTarjetas = remember { entryPoint.resolutorDeTarjetas() }
    val pendientesDeTarjetas by solicitudesDeTarjetas.solicitudes.collectAsState()
    val resultadosRecuperados by resolutorDeTarjetas.ventasListas.collectAsState()
    val cobrosRecuperadosDeSaldo by resolutorDeTarjetas.recuperados.collectAsState()
    // hz:655766e6:D1: la sesión de AHORA; «Cambiar usuario» entre dos puestos iguales no rearma esta pantalla (D17).
    val sesionDeTarjetas by resolutorDeTarjetas.sesion.collectAsState()
    val cuentasPorOfrecerDeSaldo by resolutorDeTarjetas.porOfrecerAlArrancar.collectAsState()
    val almacenDeTarjetas = remember { entryPoint.secureStorage() }
    val contextoDeTarjetas = remember { almacenDeTarjetas.userId to almacenDeTarjetas.venueId }
    var cuentasDeSaldoCerradas by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    val resultadosDeTarjetas = remember { mutableStateListOf<Pair<String?,String>>() }
    val resultadosVistos = remember { mutableStateListOf<String>() }
    fun abrirResultadoDeTarjetas(orderId: String) {
        val s = solicitudesDeTarjetas.delNegocio(entryPoint.secureStorage().venueId.orEmpty())
            .firstOrNull { it.tipo == "GIFT_CARD_SALE" && it.orderId == orderId }
        if (resultadosDeTarjetas.none { it.second == orderId }) resultadosDeTarjetas.add(s?.llave to orderId)
        s?.llave?.let { if (it !in resultadosVistos) resultadosVistos.add(it) }
    }
    // hz:a23ac506:D1: con la caja tapada el resultado que se abre solo espera a que se destape (si ya estaba abierto, queda debajo
    // del candado con lo tecleado).
    LaunchedEffect(resultadosRecuperados, pendientesDeTarjetas, avisosEsperan) {
        if (avisosEsperan) return@LaunchedEffect
        pendientesDeTarjetas.filter { it.venueId == entryPoint.secureStorage().venueId && it.tipo == "GIFT_CARD_SALE" &&
            it.llave in resultadosRecuperados && it.llave !in resultadosVistos }.forEach { s -> s.orderId?.let(::abrirResultadoDeTarjetas) }
    }
    resultadosDeTarjetas.firstOrNull()?.let { (llave, orderId) ->
        key(orderId) {
            androidx.compose.ui.window.Dialog(onDismissRequest={resultadosDeTarjetas.removeAt(0)},
                properties=androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth=false)) {
                com.avoqado.pos.designsystem.components.ImmersiveWindow()
                Box(Modifier.fillMaxSize().anilloDeFoco()) { com.avoqado.pos.giftcards.presentation.ResultadoDeVentaScreen(llave,orderId,onSalir={resultadosDeTarjetas.removeAt(0)}) }
            }
        }
    }

    val vigilanteDePedidos = remember { entryPoint.vigilanteDePedidosEnLinea() }
    val candadoEnLaCaja = remember { entryPoint.candadoDePantalla() }
    val estadoDelCandadoEnLaCaja by candadoEnLaCaja.estado.collectAsState()
    // Rappi/Uber: la franja «Nuevo pedido de Rappi #folio» en cualquier pantalla (12-nov-2026).
    val vigilanteDeReparto = remember { entryPoint.vigilanteDeReparto() }
    val impresionDePedidos = remember { entryPoint.impresionDePedidoEnLinea() }
    // hz:308c6202:D1: se crea al entrar: así ya leyó su interruptor cuando la cajera abre la hoja «Abrir caja».
    val papelDeApertura = remember { entryPoint.papelDeApertura() }
    // PIN de autorización de gerente. Va aquí, en la raíz y junto al diálogo de
    // 403, para que exista UNA sola instancia sin importar qué pantalla disparó
    // la acción bloqueada.
    val overrideCoordinator = remember { entryPoint.managerOverrideCoordinator() }
    val overrideSecureStorage = remember { entryPoint.secureStorage() }
    val sesionActual by overrideSecureStorage.generacionDeSesion.collectAsState()
    VentanaDeRechazo(remember { entryPoint.errorNotifier() }, sesionActual, tapada)
    // Debajo de las dos de abajo, y con la misma llave: lo que falta saber o entregar de un anticipo (hz:0e9fdf20:D24).
    key(isTablet) {
        com.avoqado.pos.reservations.presentation.detail.EntregarLoDevuelto(
            remember { entryPoint.toquesEnLaCaja() }, remember(sesionActual) { overrideSecureStorage.venueId }, sesionActual,
        )
    }
    // Antes va el reembolso en camino y cómo quedó (hz:801a9cf9:D2): el PIN sale encima. Con [isTablet] de llave: en WINDOWS, al cruzar de
    // ancho a angosto lo de abajo vuelve a abrir sus ventanas y quedarían encima de estas dos.
    key(isTablet) {
        com.avoqado.pos.transactions.presentation.PantallaDelReembolso(sesionActual)
        TecladoDelGerente(overrideCoordinator) { overrideSecureStorage.venueId }
    }

    var showTimeClock by remember { mutableStateOf(false) }
    var showSwitchUser by remember { mutableStateOf(false) }
    var moreTabReselectionTick by remember { mutableIntStateOf(0) }

    // La pestaña que marca la barra: la de la ruta actual o, si la pantalla no es pestaña (lista de
    // espera, «Mi clase ahora»…), la última en la que estuvo el cajero. Ver `PestanaDeLaBarra`.
    val pestanaDeLaRuta = graphVisibleTabs.firstOrNull { tab ->
        currentDestination?.hierarchy?.any { it.route == tab.route } == true
    }
    LaunchedEffect(pestanaDeLaRuta) { if (pestanaDeLaRuta != null) ultimaPestana = pestanaDeLaRuta }
    val pestanaMarcada = PestanaDeLaBarra.marcada(pestanaDeLaRuta, ultimaPestana, graphVisibleTabs, pestanaDeRegreso)
    // «Ver» del banner de «Pedidos en línea»: debe abrir la bandeja desde CUALQUIER pantalla. Aquí (siempre compuesto) se lleva
    // a la pestaña «Más»; allí `MoreMenuScreen` abre la superposición y llama `bandejaAtendida()`. Es un StateFlow, no un evento,
    // para que el toque no se pierda si «Más» todavía no está compuesta.
    val bandejaSolicitada by vigilanteDePedidos.bandejaSolicitada.collectAsState()
    // Mientras se guarda un alta o se cobra una mesa no se cambia de pestaña: al terminar se vuelve a intentar.
    val guardandoAlta by com.avoqado.pos.bloqueo.PantallaDelPos.guardandoAlta.collectAsState()
    // Y no antes de saber en qué pantalla está: al girar con un «Ver» en espera, navegar sin el grafo puesto truena la app (hz:d4b40380:D3).
    LaunchedEffect(bandejaSolicitada, guardandoAlta, isPaying, rutaConocida) {
        if (bandejaSolicitada && rutaConocida && pestanaDeLaRuta != MainTab.MORE) navigateToTab(MainTab.MORE, aSuRaiz = true)
    }
    // Le quitaron la sección con su pestaña abierta: se sale de ella.
    val enPestanaSinPermiso = MainTab.entries.any { it.route == currentDestination?.route && it !in allowedTabs }
    LaunchedEffect(enPestanaSinPermiso, guardandoAlta, isPaying) { if (enPestanaSinPermiso) navigateToTab(graphVisibleTabs.first()) }
    fun tocarPestana(tab: MainTab) {
        // Antes que nada: tocar «Más» otra vez cierra lo de encima, también el formulario que está guardando (hz:94a235df:D4).
        if (com.avoqado.pos.bloqueo.PantallaDelPos.guardandoAlta.value) return
        if (tab == MainTab.MORE && tab == pestanaMarcada) moreTabReselectionTick++
        when (PestanaDeLaBarra.alTocar(tab, pestanaMarcada, enUnaPestana = pestanaDeLaRuta != null)) {
            PestanaDeLaBarra.AlTocar.VOLVER_A_SU_RAIZ ->
                if (!navController.popBackStack(tab.route, inclusive = false)) navigateToTab(tab)
            PestanaDeLaBarra.AlTocar.NAVEGAR -> navigateToTab(tab)
        }
    }

    val isExchanging = currentDestination?.route == EXCHANGE_ROUTE
    // El `.value` directo además del recolectado: éste se entera un cuadro después, y ahí «atrás» ya sacaba a la cajera (hz:7bbc2870:D1).
    fun cobrandoEn(ruta: String?) = PestanaDeLaBarra.cobrandoEnCobrar(
        cobroDeCobrarAbierto || com.avoqado.pos.bloqueo.PantallaDelPos.cobroAbierto.value, ruta, sucursalSinVentas = !almacenDeTarjetas.avisoSinVentas.isNullOrBlank())
    val cobrandoEnCobrar = cobrandoEn(currentDestination?.route)
    // hz:9a208117:D1: el número de «Alertas» y la franja de una reserva de mesa en línea.
    val vigilanteDeAvisos = remember { entryPoint.vigilanteDeAvisos() }
    val notificacionesSinLeer by vigilanteDeAvisos.sinLeer.collectAsState()
    val avisoDeMesa by vigilanteDeAvisos.deMesa.collectAsState()
    val alcanceDeAvisos = rememberCoroutineScope()
    val franjaDeReservaDeMesa: @Composable () -> Unit = {
        val ventanasAbiertas by com.avoqado.pos.bloqueo.PantallaDelPos.ventanasAbiertas.collectAsState()
        val ventaAMedias = carritoVivo?.cartState?.collectAsState()?.value?.isEmpty == false
        val importeTecleado by com.avoqado.pos.bloqueo.PantallaDelPos.importeTecleado.collectAsState()
        val tecladoAbierto = WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current) > 0
        com.avoqado.pos.notifications.presentation.FranjaDeReservaDeMesa(
            aviso = avisoDeMesa,
            libre = enRaizDePestana && ventanasAbiertas == 0 && !tapada && !guardandoAlta && !tecladoAbierto && !importeTecleado &&
                !(ventaAMedias && pestanaDeLaRuta == MainTab.CHECKOUT),
            cobrando = isPaying || isExchanging || cobrandoEnCobrar,
            quieta = { candadoEnLaCaja.quietaPor(3_000) },
            onVer = { aviso ->
                alcanceDeAvisos.launch { entryPoint.avisosDelPersonal().markAsRead(aviso.id) }
                val destino = com.avoqado.pos.notifications.presentation.decidirDestino(aviso, almacenDeTarjetas.venueId, almacenDeTarjetas.venuesList)
                if (destino is com.avoqado.pos.notifications.presentation.DestinoDelAviso.Reserva) {
                    navController.navigate("reservations/${destino.id}") { launchSingleTop = true }
                } else {
                    navigateToTab(MainTab.NOTIFICATIONS)
                }
            },
            onEntendido = { vigilanteDeAvisos.entendido() },
        )
    }
    // Toda pestaña se registra con ésta y no con `composable` a secas: ver `AtrasEnLasPestanas.kt`.
    fun NavGraphBuilder.pestana(tab: MainTab, contenido: @Composable () -> Unit) {
        // «Atrás» va a la de inicio anotándola, como tocarla: si encima hay una mesa, la barra ya no se queda en «Cobrar» (hz:94a235df:D6).
        pestana(
            navController, tab.route, cobrando = { cobrandoEn(tab.route) }, regreso = { pestanaDeRegreso.route },
            volver = { navigateToTab(pestanaDeRegreso) }, contenido = contenido,
        )
    }
    // hz:e218a244:D1 (Codex r2 #1): esta pantalla se va (otro modo, otra terminal, otra persona): su carrito ya no es el de «Cobrar».
    // La marca de ESTA pantalla: sobrevive al giro (el carrito también) y cambia con otro modo, terminal o persona (Codex r3 #1, r4 #1).
    // Girar la tablet recrea la Activity pero el carrito sigue vivo: ahí no se suelta (igual que CheckoutScreen).
    val pantallaDelCarrito = androidx.compose.runtime.saveable.rememberSaveable { java.util.UUID.randomUUID().toString() }
    val actividadDelCarrito = LocalContext.current.findActivity()
    DisposableEffect(Unit) { onDispose { if (actividadDelCarrito?.isChangingConfigurations != true) soltarCarritoDeCobrar(pantallaDelCarrito) } }
    var cuentaConSaldoDeArranque by rememberSaveable { mutableStateOf<String?>(null) }
    androidx.compose.runtime.CompositionLocalProvider(
        com.avoqado.pos.payment.presentation.LocalResultadoDeTarjetas provides ::abrirResultadoDeTarjetas,
        com.avoqado.pos.payment.presentation.LocalCuentaDelCarrito provides { carritoVivo?.cuentaLigada() },
        com.avoqado.pos.payment.presentation.LocalSolicitudesDeSaldo provides pendientesDeTarjetas,
        com.avoqado.pos.payment.presentation.LocalCuentasDeSaldoCerradas provides cuentasDeSaldoCerradas,
        com.avoqado.pos.payment.presentation.LocalCerrarCuentaDeSaldo provides { id ->
            if (contextoDeTarjetas == (almacenDeTarjetas.userId to almacenDeTarjetas.venueId) && id !in cuentasDeSaldoCerradas)
                cuentasDeSaldoCerradas = ArrayList(cuentasDeSaldoCerradas + id)
        },
    ) {
    com.avoqado.pos.giftcards.presentation.AvisoDeCobroRecuperado(cobrosRecuperadosDeSaldo, cuentasPorOfrecerDeSaldo,
        sesionDeTarjetas, contextoActual = { almacenDeTarjetas.userId to almacenDeTarjetas.venueId }, alVer = { aviso ->
            when (aviso) {
                is AvisoDeSaldo.Cobro -> { resolutorDeTarjetas.visto(aviso.cobro.paymentId); resolutorDeTarjetas.ofrecido(aviso.cobro.orderId) }
                is AvisoDeSaldo.Cuenta -> aviso.cuenta.orderId?.let(resolutorDeTarjetas::ofrecido)
            }
        }, onAbrirCuenta = { cuentaConSaldoDeArranque = it },
        // Con otro cobro a la vista espera: su «Continuar» abría un cobro encima del de la mesa (hz:d4b40380:D3) o del de «Cobrar», y en
        // WINDOWS F4, F5 y Esc le llegaban al de atrás (hz:e2e4d9ec:D1).
        otraPantallaAbierta = avisosEsperan || resultadosDeTarjetas.isNotEmpty() || cuentaConSaldoDeArranque != null || isPaying || cobroDeCobrarAbierto)
    cuentaConSaldoDeArranque?.let { id -> com.avoqado.pos.payment.presentation.CobroDeCuentaScreen(id,
        onSalir = { cuentaConSaldoDeArranque = null }) }

    if (isTablet) {
        // iPad-style: custom capsule tab bar at bottom.
        // 🔴 DERIVADO de la navegación real (como ya hacía la barra de teléfono):
        // con un `remember` paralelo, cambiar de modo/sucursal navegaba al tab
        // nuevo pero la píldora se quedaba en el tab viejo ("Más" resaltado
        // sobre la pantalla de Mesas).
        val selectedTab = pestanaMarcada
        // Si entra otra persona, toda esta pantalla se rehace (`key(contentKey)`): basta leerlas una vez.
        // Por sesión: con tu PROPIO PIN esta pantalla no se rehace, y entrar puede traer tu nombre ya corregido en el panel.
        val sesionDeLaBarra by almacenDeTarjetas.generacionDeSesion.collectAsState()
        val inicialesDeLaSesion = remember(sesionDeLaBarra) {
            initialsFor("${almacenDeTarjetas.userFirstName.orEmpty()} ${almacenDeTarjetas.userLastName.orEmpty()}", almacenDeTarjetas.userEmail)
        }

        Scaffold(
            contentWindowInsets = WindowInsets.statusBars,
            topBar = {
                androidx.compose.foundation.layout.Column {
                    ConnectivityBanner(
                        visible = showOfflineBanner,
                        pendingSync = offlinePendingCount,
                        avisoDeLaCaja = avisoDeCobrosRetenidos,
                        avisoDeCocina = avisoDeCocinaSinRed,
                        avisoDeRacha = avisoDeRacha,
                        avisoDePantallas = avisoDePantallas,
                    )
                    // Bloqueo de pantalla (hz:5e806e4b): prendido sin poder armarse ⇒ la franja lo dice (y pide el PIN si hace falta).
                    com.avoqado.pos.bloqueo.FranjaDelBloqueo(estadoDelCandadoEnLaCaja.armado, candadoEnLaCaja::aprender)
                    com.avoqado.pos.onlineorders.presentation.BannerDePedidoEnLinea(vigilanteDePedidos)
                    // D661 (Ruling 19): los pagados con tarjeta en línea por abrir; puede verse junto con el de arriba.
                    com.avoqado.pos.onlineorders.presentation.BannerDePagadosEnLinea(vigilanteDePedidos)
                    com.avoqado.pos.onlineorders.presentation.BannerDeComandaIncompleta(impresionDePedidos, roleManager.canOperateOnlineOrders)
                    com.avoqado.pos.cashdrawer.presentation.FranjaDelPapelDeApertura(papelDeApertura, almacenDeTarjetas.venueId) { roleManager.puedeOperarCajon }
                    com.avoqado.pos.kds.presentation.BannerDeReparto(vigilanteDeReparto)
                    franjaDeReservaDeMesa()
                    com.avoqado.pos.sync.presentation.QuarantineBanner(count=salesBannerCount,
                        historyAvailable=salesSummary==null && roleManager.canResolveQuarantine,historyUnavailable=q15HistoryUnavailable,
                        actionLabel=salesBannerActionLabel,applied=salesBannerApplied) {
                        com.avoqado.pos.sync.presentation.openSalesNoticeBanner(
                            abreVentas, MainTab.TRANSACTIONS in allowedTabs, salesOutside,
                            onPendingSales={ pendingCourtesyId=null;pendingSalesRequest++;navigateToTab(MainTab.TRANSACTIONS) },
                            onQuarantine={ showQuarantineSheet=true },
                        )
                    }
                    // Cancelaciones de cobro que no se pudieron confirmar: se ven aquí —Cobrar
                    // incluido— y se resuelven en la misma hoja de pendientes.
                    com.avoqado.pos.sync.presentation.CancelacionesPendientesBanner { showQuarantineSheet = true }
                }
            },
            bottomBar = {
                // Durante el cobro el tab bar se esconde: el diálogo del pago no
                // cubre la pantalla completa y este quedaba asomando y tocable.
                if (!isPaying && !isExchanging && !cobrandoEnCobrar) TabletTabBar(
                    visibleTabs = graphVisibleTabs,
                    selectedTab = selectedTab,
                    onTabSelected = { tab -> tocarPestana(tab) },
                    onClockTap = { showTimeClock = true },
                    iniciales = inicialesDeLaSesion,
                    onUserTap = { showSwitchUser = true },
                    pendingPaymentCount = pendingPaymentCount,
                    pendingSalesCount = pendingSalesCount,
                    notificacionesSinLeer = notificacionesSinLeer,
                )
            },
        ) { innerPadding ->
            NavHostDelPos(
                navController = navController,
                startDestination = startTab.route,
                modifier = Modifier.padding(innerPadding),
            ) {
                pestana(MainTab.CHECKOUT) {
                    // hz:ddfcd1d0:D5: en una sucursal que no vende, el aviso en lugar de la caja (también sin red: dato guardado).
                    val sinVentas = almacenDeTarjetas.avisoSinVentas
                    if (!sinVentas.isNullOrBlank()) return@pestana SucursalSinVentas(sinVentas)
                    val carrito: com.avoqado.pos.pos.presentation.cart.CartViewModel = hiltViewModel()
                    SideEffect { carritoVivo = carrito; anotarCarritoDeCobrar(pantallaDelCarrito, carrito::guardarAlEntrarOtraPersona, carrito::motivoParaNoCambiarDePersona, carrito::hayVentaEnCobrar) } // hz:e218a244:D1
                    CheckoutScreen(isTablet = true, cartViewModel = carrito, roleManager = roleManager, onResultadoDeTarjetas = ::abrirResultadoDeTarjetas, onOpenReservation = { id -> navController.navigate("reservations/$id") { launchSingleTop = true } })
                }
                pestana(MainTab.TABLES) {
                    val sinVentas = almacenDeTarjetas.avisoSinVentas
                    if (!sinVentas.isNullOrBlank()) return@pestana SucursalSinVentas(sinVentas)
                    com.avoqado.pos.tables.presentation.TablesScreen(
                        // Same save/restore discipline the bottom bar uses —
                        // a plain navigate() here corrupts the per-tab stacks.
                        onGoToCheckout = { navigateToTab(MainTab.CHECKOUT) },
                        onOpenTableOrder = { navController.navigate("table-order") },
                        isTablet = true,
                    )
                }
                composable("table-order") {
                    com.avoqado.pos.tables.presentation.TableOrderScreen(
                        isTablet = true,
                        onExit = { navController.cerrarLaMesa() },
                        onRevisarCobro = { showQuarantineSheet = true },
                        onPagar = {
                            navController.popBackStack()
                            navigateToTab(MainTab.CHECKOUT)
                        },
                    )
                }
                pestana(MainTab.INVENTORY) { InventoryScreen(isTablet = true) }
                pestana(MainTab.TRANSACTIONS) {
                    TransactionsScreen(isTablet = true, openPendingsRequest = pendingSalesRequest, reviewCourtesyPaymentId = pendingCourtesyId, onCourtesyNavigationConsumed = { pendingCourtesyId=null }, onOpenExchange = { navController.navigate(EXCHANGE_ROUTE) { launchSingleTop = true } })
                }
                composable(EXCHANGE_ROUTE) { ExchangeDestination(navController, it) }
                pestana(MainTab.NOTIFICATIONS) {
                    NotificationsScreen(
                        // El aviso lleva a su pestaña: antes tocarlo sólo lo
                        // marcaba como leído y la acción no iba a ninguna parte.
                        onOpenTab = { tab ->
                            // hz:a3cf9914:D28 (4c): sin la casilla de esa sección no se entra; el aviso queda sólo como leído (como
                            // uno sin destino).
                            if (graphSnapshot.abreDesdeUnAviso(tab)) navigateToTab(tab)
                        },
                        // «Ver reserva»: la misma ruta del detalle que abre el calendario.
                        onOpenReservation = { id -> navController.navigate("reservations/$id") },
                    )
                }
                pestana(MainTab.MORE) {
                    MoreMenuScreen(
                        onLogout = onLogout,
                        moreTabReselectionTick = moreTabReselectionTick,
                        onActivateReservations = { navController.navigate("activate-reservations") },
                        onOpenWaitlist = { navController.navigate("waitlist") },
                        onOpenMyClass = { navController.navigate("my-class-now") },
                        onTabsShouldRefresh = onTabsShouldRefresh,
                        antesDeCambiarUsuario = motivoParaNoCambiarUsuario,
                    )
                }
                pestana(MainTab.CALENDAR) {
                    com.avoqado.pos.reservations.presentation.calendar.CalendarTabHost(
                        onOpenReservation = { id -> navController.navigate("reservations/$id") },
                        onOpenClassSession = { id -> navController.navigate("class-sessions/$id") },
                        onOpenSettings = { navController.navigate("calendar/settings") },
                        onCreateReservation = { date, time, walkin ->
                            val timeStr = time.format(DateTimeFormatter.ofPattern("HH:mm"))
                            navController.navigate(
                                "reservations/create?date=$date&time=$timeStr&walkin=$walkin",
                            )
                        },
                        onCreateClassSession = { date, time ->
                            val timeStr = time.format(DateTimeFormatter.ofPattern("HH:mm"))
                            navController.navigate("class-sessions/create?date=$date&time=$timeStr")
                        },
                    )
                }
                composable("calendar/settings") {
                    val parentEntry = remember(it) {
                        navController.getBackStackEntry(MainTab.CALENDAR.route)
                    }
                    com.avoqado.pos.reservations.presentation.calendar.CalendarSettingsSheet(
                        onClose = { navController.popBackStack() },
                        viewModel = hiltViewModel(parentEntry),
                    )
                }
                composable("my-class-now") {
                    com.avoqado.pos.reservations.presentation.coach.MyClassNowScreen(
                        onBack = { navController.popBackStack() },
                    )
                }
                composable("activate-reservations") { esta ->
                    com.avoqado.pos.reservations.presentation.onboarding.ActivateReservationsScreen(
                        onActivated = {
                            onTabsShouldRefresh()
                            navController.cierraDesde(esta)
                        },
                        onBack = { navController.popBackStack() },
                    )
                }
                composable("waitlist") {
                    com.avoqado.pos.reservations.presentation.waitlist.WaitlistScreen(
                        onClose = { navController.popBackStack() },
                        onPromote = { entry ->
                            val params = buildString {
                                append("reservations/create?promoteWaitlistId=").append(entry.id)
                                entry.customerId?.let { append("&prefillCustomerId=").append(it) }
                                // También el de un cliente: sin él, su renglón decía «Seleccionar cliente».
                                nombreDeQuienReserva(entry.customer, entry.guestName)?.let {
                                    append("&prefillGuestName=").append(encodeNavArg(it))
                                }
                                // hz:fa9494ad:D9 (Codex p1 #4): con su teléfono, el SERVIDOR reconoce si ya tiene esa cita.
                                if (entry.customerId == null && !entry.guestPhone.isNullOrBlank()) {
                                    append("&prefillGuestPhone=").append(encodeNavArg(entry.guestPhone))
                                }
                                append("&prefillPartySize=").append(entry.partySize)
                                append("&prefillStart=").append(
                                    encodeNavArg(entry.desiredStartAt),
                                )
                            }
                            navController.navigate(params)
                        },
                    )
                }
                composable("reservations/list") {
                    ReservationsListScreen(
                        onOpenDetail = { id -> navController.navigate("reservations/$id") },
                        formatter = formatter,
                    )
                }
                composable(
                    route = "reservations/create?date={date}&time={time}&walkin={walkin}&promoteWaitlistId={promoteWaitlistId}&prefillCustomerId={prefillCustomerId}&prefillGuestName={prefillGuestName}&prefillGuestPhone={prefillGuestPhone}&prefillPartySize={prefillPartySize}&prefillStart={prefillStart}",
                    arguments = listOf(
                        navArgument("date") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                        navArgument("time") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                        navArgument("walkin") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = "false"
                        },
                        navArgument("promoteWaitlistId") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                        navArgument("prefillCustomerId") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                        navArgument("prefillGuestName") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                        navArgument("prefillGuestPhone") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                        navArgument("prefillPartySize") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                        navArgument("prefillStart") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                    ),
                ) {
                    com.avoqado.pos.reservations.presentation.create.CreateReservationScreen(
                        onClose = { navController.popBackStack() },
                        onOpenReservation = { id ->
                            navController.popBackStack()
                            navController.navigate("reservations/$id")
                        },
                    )
                }
                composable(
                    route = "class-sessions/create?date={date}&time={time}",
                    arguments = listOf(
                        navArgument("date") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                        navArgument("time") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                    ),
                ) {
                    com.avoqado.pos.reservations.presentation.classsessions.CreateClassSessionScreen(
                        onClose = { navController.popBackStack() },
                    )
                }
                composable(
                    "class-sessions/{sessionId}",
                    arguments = listOf(navArgument("sessionId") { type = NavType.StringType }),
                ) { backStackEntry ->
                    val id = backStackEntry.arguments?.getString("sessionId") ?: return@composable
                    com.avoqado.pos.reservations.presentation.classsessions.ClassSessionDetailScreen(
                        onClose = { navController.popBackStack() },
                        onEdit = { navController.navigate("class-sessions/$id/edit") },
                        onChargeSeeded = if (MainTab.CHECKOUT in graphVisibleTabs) ({ navigateToTab(MainTab.CHECKOUT) }) else null,
                    )
                }
                composable(
                    "class-sessions/{sessionId}/edit",
                    arguments = listOf(navArgument("sessionId") { type = NavType.StringType }),
                ) {
                    com.avoqado.pos.reservations.presentation.classsessions.ClassSessionEditScreen(
                        onClose = { navController.popBackStack() },
                    )
                }
                composable(
                    "reservations/{reservationId}",
                    arguments = listOf(navArgument("reservationId") { type = NavType.StringType }),
                ) { backStackEntry ->
                    val id = backStackEntry.arguments?.getString("reservationId") ?: return@composable
                    com.avoqado.pos.reservations.presentation.detail.ReservationDetailScreen(
                        onClose = { navController.cierraDesde(backStackEntry) },
                        onEdit = { navController.abreDesde(backStackEntry, "reservations/edit/$id") },
                        onReschedule = { navController.abreDesde(backStackEntry, "reservations/$id/reschedule") },
                        onCancel = { navController.abreDesde(backStackEntry, "reservations/$id/cancel?startsAt=${encodeNavArg(it)}") },
                        estaEncima = { navController.estaEncima(backStackEntry) },
                        formatter = formatter,
                    )
                }
                composable(
                    route = "reservations/edit/{editingId}",
                    arguments = listOf(navArgument("editingId") { type = NavType.StringType }),
                ) { formulario ->
                    com.avoqado.pos.reservations.presentation.create.CreateReservationScreen(
                        onClose = { navController.cierraDesde(formulario) },
                        onOpenReservation = { id ->
                            navController.popBackStack()
                            navController.navigate("reservations/$id")
                        },
                    )
                }
                composable(
                    "reservations/{reservationId}/cancel?startsAt={startsAt}",
                    arguments = listOf(
                        navArgument("reservationId") { type = NavType.StringType },
                        navArgument("startsAt") { type = NavType.StringType; nullable = true },
                    ),
                ) { hoja ->
                    com.avoqado.pos.reservations.presentation.detail.CancelReservationSheet(
                        onDismiss = { navController.cierraDesde(hoja) },
                        formatter = formatter,
                    )
                }
                composable(
                    "reservations/{reservationId}/reschedule",
                    arguments = listOf(navArgument("reservationId") { type = NavType.StringType }),
                ) { hoja ->
                    val tz = remember(formatter) { formatter.zoneId() }
                    com.avoqado.pos.reservations.presentation.detail.RescheduleSheet(
                        venueTimezone = tz,
                        onDismiss = { navController.cierraDesde(hoja) },
                    )
                }
            }
        }
    } else {
        // iPhone-style: standard NavigationBar
        Scaffold(
            // Como en la tablet: sin el alto de la barra del sistema abajo. La app la esconde,
            // pero en Android 9 (N86) el sistema sigue reportándola (48 dp) y dejaba una franja
            // vacía debajo de la barra de pestañas, y bajo Cambio cuando la barra no se muestra.
            contentWindowInsets = WindowInsets.statusBars,
            topBar = {
                androidx.compose.foundation.layout.Column {
                    ConnectivityBanner(
                        visible = showOfflineBanner,
                        pendingSync = offlinePendingCount,
                        avisoDeLaCaja = avisoDeCobrosRetenidos,
                        avisoDeCocina = avisoDeCocinaSinRed,
                        avisoDeRacha = avisoDeRacha,
                        avisoDePantallas = avisoDePantallas,
                    )
                    // Bloqueo de pantalla (hz:5e806e4b): prendido sin poder armarse ⇒ la franja lo dice (y pide el PIN si hace falta).
                    com.avoqado.pos.bloqueo.FranjaDelBloqueo(estadoDelCandadoEnLaCaja.armado, candadoEnLaCaja::aprender)
                    com.avoqado.pos.onlineorders.presentation.BannerDePedidoEnLinea(vigilanteDePedidos)
                    // D661 (Ruling 19): los pagados con tarjeta en línea por abrir; puede verse junto con el de arriba.
                    com.avoqado.pos.onlineorders.presentation.BannerDePagadosEnLinea(vigilanteDePedidos)
                    com.avoqado.pos.onlineorders.presentation.BannerDeComandaIncompleta(impresionDePedidos, roleManager.canOperateOnlineOrders)
                    com.avoqado.pos.cashdrawer.presentation.FranjaDelPapelDeApertura(papelDeApertura, almacenDeTarjetas.venueId) { roleManager.puedeOperarCajon }
                    com.avoqado.pos.kds.presentation.BannerDeReparto(vigilanteDeReparto)
                    franjaDeReservaDeMesa()
                    com.avoqado.pos.sync.presentation.QuarantineBanner(count=salesBannerCount,
                        historyAvailable=salesSummary==null && roleManager.canResolveQuarantine,historyUnavailable=q15HistoryUnavailable,
                        actionLabel=salesBannerActionLabel,applied=salesBannerApplied) {
                        com.avoqado.pos.sync.presentation.openSalesNoticeBanner(
                            abreVentas, MainTab.TRANSACTIONS in allowedTabs, salesOutside,
                            onPendingSales={ pendingCourtesyId=null;pendingSalesRequest++;navigateToTab(MainTab.TRANSACTIONS) },
                            onQuarantine={ showQuarantineSheet=true },
                        )
                    }
                    // Cancelaciones de cobro que no se pudieron confirmar: se ven aquí —Cobrar
                    // incluido— y se resuelven en la misma hoja de pendientes.
                    com.avoqado.pos.sync.presentation.CancelacionesPendientesBanner { showQuarantineSheet = true }
                }
            },
            bottomBar = {
                // Mismo criterio que el layout de tablet: durante el cobro no se
                // muestra, porque asoma por debajo del diálogo del pago.
                // Pegada a la orilla, sin el relleno de la barra del sistema (ver TabletTabBar):
                // si el cajero la asoma con un deslizón, se encima unos segundos y se va sola.
                if (!isPaying && !isExchanging && !cobrandoEnCobrar) NavigationBar(windowInsets = WindowInsets(0, 0, 0, 0)) {
                    graphVisibleTabs.forEach { tab ->
                        val selected = tab == pestanaMarcada
                        NavigationBarItem(
                            selected = selected,
                            onClick = { tocarPestana(tab) },
                            icon = {
                                val icon = if (selected) tab.selectedIcon else tab.unselectedIcon
                                when {
                                    tab == MainTab.CHECKOUT && pendingPaymentCount > 0 -> {
                                        BadgedBox(badge = { Badge { Text("$pendingPaymentCount") } }) {
                                            Icon(icon, contentDescription = tab.label)
                                        }
                                    }
                                    tab == MainTab.TRANSACTIONS && pendingSalesCount > 0 -> {
                                        BadgedBox(badge = { Badge { Text("$pendingSalesCount") } }) {
                                            Icon(icon, contentDescription = tab.label)
                                        }
                                    }
                                    tab == MainTab.NOTIFICATIONS && notificacionesSinLeer > 0 -> {
                                        BadgedBox(badge = { Badge { Text(com.avoqado.pos.notifications.data.textoDeSinLeer(notificacionesSinLeer)) } }) {
                                            Icon(icon, contentDescription = tab.label)
                                        }
                                    }
                                    else -> {
                                        Icon(icon, contentDescription = tab.label)
                                    }
                                }
                            },
                            label = { EtiquetaDePestana(tab.shortLabel) },
                        )
                    }
                }
            },
        ) { innerPadding ->
            NavHostDelPos(
                navController = navController,
                startDestination = startTab.route,
                modifier = Modifier.padding(innerPadding),
            ) {
                pestana(MainTab.CHECKOUT) {
                    // hz:ddfcd1d0:D5: en una sucursal que no vende, el aviso en lugar de la caja (también sin red: dato guardado).
                    val sinVentas = almacenDeTarjetas.avisoSinVentas
                    if (!sinVentas.isNullOrBlank()) return@pestana SucursalSinVentas(sinVentas)
                    val carrito: com.avoqado.pos.pos.presentation.cart.CartViewModel = hiltViewModel()
                    SideEffect { carritoVivo = carrito; anotarCarritoDeCobrar(pantallaDelCarrito, carrito::guardarAlEntrarOtraPersona, carrito::motivoParaNoCambiarDePersona, carrito::hayVentaEnCobrar) } // hz:e218a244:D1
                    CheckoutScreen(isTablet = false, cartViewModel = carrito, roleManager = roleManager, onResultadoDeTarjetas = ::abrirResultadoDeTarjetas, onOpenReservation = { id -> navController.navigate("reservations/$id") { launchSingleTop = true } })
                }
                pestana(MainTab.TABLES) {
                    val sinVentas = almacenDeTarjetas.avisoSinVentas
                    if (!sinVentas.isNullOrBlank()) return@pestana SucursalSinVentas(sinVentas)
                    com.avoqado.pos.tables.presentation.TablesScreen(
                        // Same save/restore discipline the bottom bar uses —
                        // a plain navigate() here corrupts the per-tab stacks.
                        onGoToCheckout = { navigateToTab(MainTab.CHECKOUT) },
                        onOpenTableOrder = { navController.navigate("table-order") },
                        isTablet = false,
                    )
                }
                composable("table-order") {
                    com.avoqado.pos.tables.presentation.TableOrderScreen(
                        isTablet = false,
                        onExit = { navController.cerrarLaMesa() },
                        onRevisarCobro = { showQuarantineSheet = true },
                        onPagar = {
                            navController.popBackStack()
                            navigateToTab(MainTab.CHECKOUT)
                        },
                    )
                }
                pestana(MainTab.INVENTORY) { InventoryScreen(isTablet = false) }
                pestana(MainTab.TRANSACTIONS) {
                    TransactionsScreen(openPendingsRequest = pendingSalesRequest, reviewCourtesyPaymentId = pendingCourtesyId, onCourtesyNavigationConsumed = { pendingCourtesyId=null }, onOpenExchange = { navController.navigate(EXCHANGE_ROUTE) { launchSingleTop = true } })
                }
                composable(EXCHANGE_ROUTE) { ExchangeDestination(navController, it) }
                pestana(MainTab.NOTIFICATIONS) {
                    NotificationsScreen(
                        // El aviso lleva a su pestaña: antes tocarlo sólo lo
                        // marcaba como leído y la acción no iba a ninguna parte.
                        onOpenTab = { tab ->
                            // hz:a3cf9914:D28 (4c): sin la casilla de esa sección no se entra; el aviso queda sólo como leído (como
                            // uno sin destino).
                            if (graphSnapshot.abreDesdeUnAviso(tab)) navigateToTab(tab)
                        },
                        // «Ver reserva»: la misma ruta del detalle que abre el calendario.
                        onOpenReservation = { id -> navController.navigate("reservations/$id") },
                    )
                }
                pestana(MainTab.MORE) {
                    MoreMenuScreen(
                        onLogout = onLogout,
                        moreTabReselectionTick = moreTabReselectionTick,
                        onActivateReservations = { navController.navigate("activate-reservations") },
                        onOpenWaitlist = { navController.navigate("waitlist") },
                        onOpenMyClass = { navController.navigate("my-class-now") },
                        onTabsShouldRefresh = onTabsShouldRefresh,
                        antesDeCambiarUsuario = motivoParaNoCambiarUsuario,
                    )
                }
                pestana(MainTab.CALENDAR) {
                    com.avoqado.pos.reservations.presentation.calendar.CalendarTabHost(
                        onOpenReservation = { id -> navController.navigate("reservations/$id") },
                        onOpenClassSession = { id -> navController.navigate("class-sessions/$id") },
                        onOpenSettings = { navController.navigate("calendar/settings") },
                        onCreateReservation = { date, time, walkin ->
                            val timeStr = time.format(DateTimeFormatter.ofPattern("HH:mm"))
                            navController.navigate(
                                "reservations/create?date=$date&time=$timeStr&walkin=$walkin",
                            )
                        },
                        onCreateClassSession = { date, time ->
                            val timeStr = time.format(DateTimeFormatter.ofPattern("HH:mm"))
                            navController.navigate("class-sessions/create?date=$date&time=$timeStr")
                        },
                    )
                }
                composable("calendar/settings") {
                    val parentEntry = remember(it) {
                        navController.getBackStackEntry(MainTab.CALENDAR.route)
                    }
                    com.avoqado.pos.reservations.presentation.calendar.CalendarSettingsSheet(
                        onClose = { navController.popBackStack() },
                        viewModel = hiltViewModel(parentEntry),
                    )
                }
                composable("my-class-now") {
                    com.avoqado.pos.reservations.presentation.coach.MyClassNowScreen(
                        onBack = { navController.popBackStack() },
                    )
                }
                composable("activate-reservations") { esta ->
                    com.avoqado.pos.reservations.presentation.onboarding.ActivateReservationsScreen(
                        onActivated = {
                            onTabsShouldRefresh()
                            navController.cierraDesde(esta)
                        },
                        onBack = { navController.popBackStack() },
                    )
                }
                composable("waitlist") {
                    com.avoqado.pos.reservations.presentation.waitlist.WaitlistScreen(
                        onClose = { navController.popBackStack() },
                        onPromote = { entry ->
                            val params = buildString {
                                append("reservations/create?promoteWaitlistId=").append(entry.id)
                                entry.customerId?.let { append("&prefillCustomerId=").append(it) }
                                // También el de un cliente: sin él, su renglón decía «Seleccionar cliente».
                                nombreDeQuienReserva(entry.customer, entry.guestName)?.let {
                                    append("&prefillGuestName=").append(encodeNavArg(it))
                                }
                                // hz:fa9494ad:D9 (Codex p1 #4): con su teléfono, el SERVIDOR reconoce si ya tiene esa cita.
                                if (entry.customerId == null && !entry.guestPhone.isNullOrBlank()) {
                                    append("&prefillGuestPhone=").append(encodeNavArg(entry.guestPhone))
                                }
                                append("&prefillPartySize=").append(entry.partySize)
                                append("&prefillStart=").append(
                                    encodeNavArg(entry.desiredStartAt),
                                )
                            }
                            navController.navigate(params)
                        },
                    )
                }
                composable("reservations/list") {
                    ReservationsListScreen(
                        onOpenDetail = { id -> navController.navigate("reservations/$id") },
                        formatter = formatter,
                    )
                }
                composable(
                    route = "reservations/create?date={date}&time={time}&walkin={walkin}&promoteWaitlistId={promoteWaitlistId}&prefillCustomerId={prefillCustomerId}&prefillGuestName={prefillGuestName}&prefillGuestPhone={prefillGuestPhone}&prefillPartySize={prefillPartySize}&prefillStart={prefillStart}",
                    arguments = listOf(
                        navArgument("date") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                        navArgument("time") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                        navArgument("walkin") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = "false"
                        },
                        navArgument("promoteWaitlistId") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                        navArgument("prefillCustomerId") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                        navArgument("prefillGuestName") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                        navArgument("prefillGuestPhone") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                        navArgument("prefillPartySize") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                        navArgument("prefillStart") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                    ),
                ) {
                    com.avoqado.pos.reservations.presentation.create.CreateReservationScreen(
                        onClose = { navController.popBackStack() },
                        onOpenReservation = { id ->
                            navController.popBackStack()
                            navController.navigate("reservations/$id")
                        },
                    )
                }
                composable(
                    route = "class-sessions/create?date={date}&time={time}",
                    arguments = listOf(
                        navArgument("date") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                        navArgument("time") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                    ),
                ) {
                    com.avoqado.pos.reservations.presentation.classsessions.CreateClassSessionScreen(
                        onClose = { navController.popBackStack() },
                    )
                }
                composable(
                    "class-sessions/{sessionId}",
                    arguments = listOf(navArgument("sessionId") { type = NavType.StringType }),
                ) { backStackEntry ->
                    val id = backStackEntry.arguments?.getString("sessionId") ?: return@composable
                    com.avoqado.pos.reservations.presentation.classsessions.ClassSessionDetailScreen(
                        onClose = { navController.popBackStack() },
                        onEdit = { navController.navigate("class-sessions/$id/edit") },
                        onChargeSeeded = if (MainTab.CHECKOUT in graphVisibleTabs) ({ navigateToTab(MainTab.CHECKOUT) }) else null,
                    )
                }
                composable(
                    "class-sessions/{sessionId}/edit",
                    arguments = listOf(navArgument("sessionId") { type = NavType.StringType }),
                ) {
                    com.avoqado.pos.reservations.presentation.classsessions.ClassSessionEditScreen(
                        onClose = { navController.popBackStack() },
                    )
                }
                composable(
                    "reservations/{reservationId}",
                    arguments = listOf(navArgument("reservationId") { type = NavType.StringType }),
                ) { backStackEntry ->
                    val id = backStackEntry.arguments?.getString("reservationId") ?: return@composable
                    com.avoqado.pos.reservations.presentation.detail.ReservationDetailScreen(
                        onClose = { navController.cierraDesde(backStackEntry) },
                        onEdit = { navController.abreDesde(backStackEntry, "reservations/edit/$id") },
                        onReschedule = { navController.abreDesde(backStackEntry, "reservations/$id/reschedule") },
                        onCancel = { navController.abreDesde(backStackEntry, "reservations/$id/cancel?startsAt=${encodeNavArg(it)}") },
                        estaEncima = { navController.estaEncima(backStackEntry) },
                        formatter = formatter,
                    )
                }
                composable(
                    route = "reservations/edit/{editingId}",
                    arguments = listOf(navArgument("editingId") { type = NavType.StringType }),
                ) { formulario ->
                    com.avoqado.pos.reservations.presentation.create.CreateReservationScreen(
                        onClose = { navController.cierraDesde(formulario) },
                        onOpenReservation = { id ->
                            navController.popBackStack()
                            navController.navigate("reservations/$id")
                        },
                    )
                }
                composable(
                    "reservations/{reservationId}/cancel?startsAt={startsAt}",
                    arguments = listOf(
                        navArgument("reservationId") { type = NavType.StringType },
                        navArgument("startsAt") { type = NavType.StringType; nullable = true },
                    ),
                ) { hoja ->
                    com.avoqado.pos.reservations.presentation.detail.CancelReservationSheet(
                        onDismiss = { navController.cierraDesde(hoja) },
                        formatter = formatter,
                    )
                }
                composable(
                    "reservations/{reservationId}/reschedule",
                    arguments = listOf(navArgument("reservationId") { type = NavType.StringType }),
                ) { hoja ->
                    val tz = remember(formatter) { formatter.zoneId() }
                    com.avoqado.pos.reservations.presentation.detail.RescheduleSheet(
                        venueTimezone = tz,
                        onDismiss = { navController.cierraDesde(hoja) },
                    )
                }
            }
        }
    }
    }

    // TimeClockSheet overlay
    if (showTimeClock) {
        TimeClockSheet(
            repository = timeEntryRepository,
            onDismiss = { showTimeClock = false },
        )
    }

    // Las iniciales de la barra: lo mismo que Más › Cambiar usuario, sin salir de la pantalla.
    if (showSwitchUser) {
        CambiarUsuario(
            motivoParaNoCambiar = motivoParaNoCambiarUsuario,
            onEntro = onTabsShouldRefresh,
            onCerrar = { showSwitchUser = false },
        )
    }
}

private const val EXCHANGE_ROUTE = "exchange"

@Composable
private fun ExchangeDestination(navController: androidx.navigation.NavHostController, entry: androidx.navigation.NavBackStackEntry) {
    // Atado a la entrada de ESTA pantalla, como «calendar/settings»: así lo pide el lint de navigation-compose.
    val parent = remember(entry) { navController.getBackStackEntry(MainTab.TRANSACTIONS.route) }
    val transactions: TransactionsViewModel = hiltViewModel(parent)
    val exchange: ExchangeViewModel = hiltViewModel()
    val exchangePayments: com.avoqado.pos.transactions.presentation.exchange.ExchangePaymentViewModel = hiltViewModel()
    val send by exchangePayments.state.collectAsState()
    val exchangeScope = rememberCoroutineScope()
    DisposableEffect(Unit) {
        com.avoqado.pos.bloqueo.PantallaDelPos.haciendoUnCambio.value = true
        onDispose { com.avoqado.pos.bloqueo.PantallaDelPos.haciendoUnCambio.value = false }
    }
    val transaction by transactions.exchangeTransaction.collectAsState()
    var leaving by remember { mutableStateOf(false) }
    LaunchedEffect(transaction?.id) {
        val sale = transaction
        if (sale == null && !leaving) {
            leaving = true
            navController.popBackStack()
        } else if (sale != null) exchange.start(sale)
    }
    LaunchedEffect(send.phase) {
        if (send.phase in setOf(com.avoqado.pos.transactions.presentation.exchange.ExchangeSendPhase.COMPLETED,
                com.avoqado.pos.transactions.presentation.exchange.ExchangeSendPhase.CANCELLED,
                com.avoqado.pos.transactions.presentation.exchange.ExchangeSendPhase.REVIEW)) transactions.refreshForExchange()
    }
    if (transaction != null) ExchangeScreen(exchange, payments = exchangePayments, onStartAgain = {
        exchangeScope.launch {
            transactions.refreshForExchange()?.let { fresh ->
                exchange.restart(fresh)
                exchangePayments.open(fresh, force = true)
            }
        }
    }, onClose = {
        if (!leaving) {
            leaving = true
            transactions.dismissExchange()
            navController.popBackStack()
        }
    })
}

/**
 * El NavHost de las dos disposiciones. Sin modo ligero (siempre en Android) es la llamada de siempre, con las transiciones
 * de la librería. En modo ligero (POS de Windows sin tarjeta de video, hz:a5fa2439:D2) cambia de pantalla sin transición.
 * 🔴 El modo se toma al MONTAR: cambiar de llamada con el NavHost ya montado lo volvería a crear y perdería lo capturado.
 * Si Skiko cae solo a software con una sesión ya abierta, las transiciones se quitan la próxima vez que se monte (entrar,
 * cambiar de sucursal o de modo). Esa PC lo recuerda en su archivo de dibujo y, desde la siguiente apertura, arranca ya en
 * modo ligero.
 */
@Composable
internal fun NavHostDelPos(
    navController: androidx.navigation.NavHostController,
    startDestination: String,
    modifier: Modifier,
    builder: androidx.navigation.NavGraphBuilder.() -> Unit,
) {
    val ligero = com.avoqado.pos.designsystem.LocalModoLigero.current
    val sinTransiciones = remember { ligero }
    val dueno = LocalDuenoDeLasPestanas.current ?: checkNotNull(LocalViewModelStoreOwner.current)
    // Navigation nunca se borra de la Activity: cada pantalla vieja se quedaba en memoria con su carrito. Pasarlo a otro dueño lo suelta.
    DisposableEffect(navController) { onDispose { navController.setLifecycleOwner(SinPantalla()) } }
    CompositionLocalProvider(LocalViewModelStoreOwner provides dueno) {
    if (sinTransiciones) {
        NavHost(
            navController = navController,
            startDestination = startDestination,
            modifier = modifier,
            enterTransition = { androidx.compose.animation.EnterTransition.None },
            exitTransition = { androidx.compose.animation.ExitTransition.None },
            popEnterTransition = { androidx.compose.animation.EnterTransition.None },
            popExitTransition = { androidx.compose.animation.ExitTransition.None },
            builder = builder,
        )
    } else {
        NavHost(navController = navController, startDestination = startDestination, modifier = modifier, builder = builder)
    }
    }
}

private class SinPantalla : androidx.lifecycle.LifecycleOwner {
    override val lifecycle = androidx.lifecycle.LifecycleRegistry(this)
}

/**
 * Encodes a value for use as a Compose Navigation query argument.
 *
 * Java's [java.net.URLEncoder] is form-urlencoded (`application/x-www-form-urlencoded`) and
 * encodes spaces as `+`, but Compose Navigation parses query strings per RFC 3986 — meaning a
 * literal `+` is preserved verbatim instead of being decoded back to a space. The result was
 * names like "Test+Waitlist+Fix" leaking into the create flow when promoting waitlist entries.
 *
 * Replacing `+` with `%20` after URLEncoder gives RFC 3986–compliant percent-encoding so the
 * receiver decodes spaces back to spaces.
 */
private fun encodeNavArg(value: String): String =
    java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

/**
 * hz:ddfcd1d0:D5 · CEDIS fase 0: lo que se ve en Cobrar y Mesas de una sucursal que no vende. Gris, no rojo: no falló nada. El almacén
 * se usa desde Inventario (contar, merma, recibir).
 */
@Composable
private fun SucursalSinVentas(aviso: String) {
    val esAlmacen = aviso.contains("almacén")
    androidx.compose.foundation.layout.Box(
        modifier = Modifier.fillMaxSize().padding(AvoqadoTheme.spacing.xxl),
        contentAlignment = androidx.compose.ui.Alignment.Center,
    ) {
        androidx.compose.foundation.layout.Column(
            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(AvoqadoTheme.spacing.md),
            modifier = Modifier.widthIn(max = 420.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.Inventory2,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(48.dp),
            )
            Text(
                text = aviso,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            Text(
                text = if (esAlmacen) {
                    "Para contar, registrar merma o recibir mercancía, entra a Inventario."
                } else {
                    "Si aquí sí se debe vender, pídele al dueño que lo revise en el panel."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
    }
}
