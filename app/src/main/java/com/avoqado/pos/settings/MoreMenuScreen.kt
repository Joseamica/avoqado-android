package com.avoqado.pos.settings

import com.avoqado.pos.designsystem.components.anilloDeFoco
import com.avoqado.pos.navigation.AtrasCierraLoDeEncima
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.zIndex
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
// Set de CONTORNO en todo el menú: es el mismo peso que los SF Symbols de iOS,
// así que las dos apps dejan de sentirse distintas. Los `AutoMirrored` son los
// que el propio Material marca como tales — la variante `filled`/no-mirrored de
// ReceiptLong, FactCheck y HelpOutline está deprecada.
import android.content.Intent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.FactCheck
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.AdminPanelSettings
import androidx.compose.material.icons.outlined.BarChart
// Edificio, no tienda: `Storefront` ya es el ícono del MODO Retail y en ese modo
// salían dos tiendas idénticas, una encima de la otra. Además empareja con el
// `building.2` que iOS ya usa para Sucursal.
import androidx.compose.material.icons.outlined.Business
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.ConfirmationNumber
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.HourglassEmpty
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.LocalFireDepartment
import androidx.compose.material.icons.outlined.LocalOffer
import androidx.compose.material.icons.outlined.ShoppingBag
import androidx.compose.material.icons.outlined.Monitor
import androidx.compose.material.icons.outlined.Payments
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Print
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.RequestQuote
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.net.toUri
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.avoqado.pos.areatickets.presentation.AreaTicketDeliveryScreen
import com.avoqado.pos.articles.presentation.ArticlesScreen
import com.avoqado.pos.auth.presentation.VenueSwitcherSheet
import com.avoqado.pos.cashdrawer.presentation.CashDrawerScreen
import com.avoqado.pos.core.domain.PlanTier
import com.avoqado.pos.core.domain.textoDePlan
import com.avoqado.pos.core.util.findActivity
import com.avoqado.pos.customers.presentation.CustomersScreen
import com.avoqado.pos.designsystem.components.TierBadge
import com.avoqado.pos.designsystem.theme.AvoqadoAdaptiveSizeClass
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.presentation.cart.VENTA_A_MEDIAS_NO_SE_GUARDA
import com.avoqado.pos.settings.domain.PreferenciasDelMenu
import com.avoqado.pos.settings.ajustes.ContenidosDelPos
import com.avoqado.pos.settings.ajustes.ContextoDeAjustes
import com.avoqado.pos.settings.ajustes.DestinoDeAjuste
import com.avoqado.pos.settings.ajustes.FUENTES_DE_AJUSTES
import com.avoqado.pos.settings.ajustes.IdsDeAjustes
import com.avoqado.pos.settings.ajustes.SeccionDeAjustes
import com.avoqado.pos.settings.ajustes.VentanaDeAjustes
import com.avoqado.pos.settings.ajustes.anchaPara
import com.avoqado.pos.settings.ajustes.catalogoDelPos
import com.avoqado.pos.settings.ajustes.combinar
import com.avoqado.pos.settings.ajustes.entradasDe
import com.avoqado.pos.settings.presentation.CustomizeMenuContent
import com.avoqado.pos.settings.domain.RepartoDeGrupos
import com.avoqado.pos.estimates.presentation.EstimatesScreen
import com.avoqado.pos.inventory.waste.domain.TextosMerma
import com.avoqado.pos.inventory.waste.presentation.LogWasteScreen
import com.avoqado.pos.inventory.waste.presentation.PendingWasteScreen
import com.avoqado.pos.inventory.waste.presentation.entradaDeMerma
import com.avoqado.pos.kds.presentation.KDSScreen
import com.avoqado.pos.orders.presentation.OrdersScreen
import com.avoqado.pos.orders.presentation.OPEN_ORDERS_STATUS_FILTER
import com.avoqado.pos.maquina.ui.PaginaDeLaMaquina
import com.avoqado.pos.printing.presentation.PaginaDeImpresoras
import com.avoqado.pos.reports.presentation.ReportsScreen
import com.avoqado.pos.reports.presentation.VentasDeHoyScreen
import com.avoqado.pos.reservations.domain.VenueMode
import com.avoqado.pos.settings.presentation.ChangeModeContent
import com.avoqado.pos.settings.presentation.ChangeModeSheet
import com.avoqado.pos.settings.presentation.posModeIcon
import com.avoqado.pos.settings.presentation.CustomerDisplayContent
import com.avoqado.pos.settings.presentation.ScreenPinningContent
import com.avoqado.pos.settings.presentation.SetupWizardScreen
import com.avoqado.pos.settings.presentation.SupportScreen
import com.avoqado.pos.timeclock.presentation.TimeClockSheet
import com.avoqado.pos.areatickets.presentation.LocalPapelDelAparato
import com.avoqado.pos.areatickets.presentation.valorDelRecuadro

@Composable
fun MoreMenuScreen(
    onLogout: () -> Unit,
    moreTabReselectionTick: Int = 0,
    onActivateReservations: () -> Unit = {},
    onOpenWaitlist: () -> Unit = {},
    onOpenMyClass: () -> Unit = {},
    onTabsShouldRefresh: () -> Unit = {},
    /** hz:e218a244:D1: lo que impide «Cambiar usuario» con la venta de «Cobrar» (un cobro parcial…), o null. */
    antesDeCambiarUsuario: () -> String? = { null },
    viewModel: MoreMenuViewModel = hiltViewModel(),
) {
    val venueName by viewModel.venueName.collectAsState()
    // El rol es POR SUCURSAL: se colecta para que cambie solo al cambiar de
    // establecimiento, en vez de quedarse pegado al de la sucursal anterior.
    val roleLabel by viewModel.roleLabel.collectAsState()
    val isSwitching by viewModel.isSwitching.collectAsState()
    val sessionGuardMessage by viewModel.sessionGuardMessage.collectAsState()
    val currentMode by viewModel.posModeManager.currentMode.collectAsState()
    // D3: el recuadro «Vales» sólo con los vales prendidos y un servidor que ya conoce el papel del aparato. Abre la MISMA
    // hoja de la primera vez (vive arriba del NavHost); sin permiso se ve en gris con la razón.
    val papelDelAparato = LocalPapelDelAparato.current
    val valorVales = papelDelAparato?.ajustes?.collectAsState()?.value?.let(::valorDelRecuadro)
    val puedeCambiarVales = papelDelAparato?.puedeConfigurar() == true
    val avisoVales = if (puedeCambiarVales) null else "Pídele a tu administrador que lo configure"
    var showVenueSwitcher by remember { mutableStateOf(false) }
    var explicaElPin by remember { mutableStateOf(false) }
    val tocarSucursal = { if (viewModel.hasMultipleVenues) showVenueSwitcher = true else explicaElPin = true }
    var showTimeClock by remember { mutableStateOf(false) }
    var showSwitchUser by remember { mutableStateOf(false) }
    var showArticles by viewModel::articulosAbiertos
    // Vive en el VM de Clientes: en un teléfono girar cambia de rama tablet/teléfono y lo guardado por posición se pierde (D10).
    val clientesVm: com.avoqado.pos.customers.presentation.CustomersViewModel = hiltViewModel()
    var showCustomers by clientesVm::clientesAbiertos
    // Guardable: girar la tablet recrea la Activity y cerraba el formulario (y con él «Imprimir comprobante»). Codex r5.
    var showLogWaste by rememberSaveable { mutableStateOf(false) }
    var showPendingWaste by viewModel::mermasPorSubirAbiertas
    var showReports by viewModel::informesAbiertos
    // hz:f240839f:D17: girar no saca de «Cuentas», tampoco en un teléfono (como las demás, hz:ddb06eb6:D6).
    var showOrders by viewModel::cuentasAbiertas
    var showOnlineOrders by rememberSaveable { mutableStateOf(false) }
    // Task 7b: filtro con el que arranca la lista de Pedidos al abrirla.
    // null = "Pedidos" normal, sin tocar filtro. Con valor: Cierre del día
    // → "Cuentas abiertas" abre la lista YA filtrada a abiertas.
    var ordersInitialStatusFilter by viewModel::filtroDeCuentas
    var showCashDrawer by rememberSaveable { mutableStateOf(false) }
    var showEndOfDay by viewModel::cierreDelDiaAbierto
    var showEstimates by viewModel::presupuestosAbiertos
    var showSupport by viewModel::soporteAbierto
    var showChangeMode by viewModel::cambioDeModoAbierto
    var showKDS by viewModel::cocinaAbierta
    var showPreparationService by viewModel::servicioYEntregasAbierto
    var showAreaTicketDelivery by viewModel::entregasPorAreaAbiertas
    // «Ajustes» en dos columnas; `ajustesEn` = la entrada donde abre (null = la raíz). Guardables: girar la tablet no la cierra.
    var ajustesAbiertos by rememberSaveable { mutableStateOf(false) }
    var ajustesEn by rememberSaveable { mutableStateOf<String?>(null) }
    val abrirAjustes: (String?) -> Unit = { id ->
        ajustesEn = id
        ajustesAbiertos = true
    }
    val screenPinned by viewModel.screenPinningManager.enabled.collectAsState()
    val customerDisplayDetected by viewModel.customerDisplayState.isPresenting.collectAsState()
    val mermaBloqueada by viewModel.mermaBloqueada.collectAsState()
    val pinDeGerentePrendido by viewModel.pinDeGerentePrendido.collectAsState()
    // Spec §5: el bloqueo de plan de la merma se le vuelve a preguntar al servidor al abrir «Más».
    LaunchedEffect(Unit) { viewModel.revalidarMerma() }
    val ajustesGuardados by viewModel.ajustesGuardados.collectAsState()
    LaunchedEffect(ajustesGuardados) { viewModel.actualizarPuesto() }
    val mermasPorSubir by viewModel.mermasPorSubir.collectAsState()
    LaunchedEffect(venueName) { viewModel.seguirMermasPorSubir() }
    // Varias cajas (Task 17): «Caja» se vuelve a decidir al cambiar la caja del aparato y al salir de «Caja» (pudo cerrarse ahí la
    // caja que quedó abierta antes de pasar a «Ninguna»).
    val cajaDelAparato by viewModel.cajaDelAparato.collectAsState()
    var cajaQueQuedoAbierta by remember { mutableStateOf(false) }
    LaunchedEffect(cajaDelAparato, showCashDrawer, venueName) { cajaQueQuedoAbierta = viewModel.hayCajaQueQuedoAbierta() }
    val entradasDeCaja = viewModel.entradasDeCaja(cajaQueQuedoAbierta)
    // hz:a3cf9914:D28 (Codex 4c r2 #4): «Caja» se vuelve a decidir AL TOCAR. «Más» y «Cierre del día» se pintaron con la lista de antes,
    // y el dueño pudo quitar la casilla mientras seguían abiertas; con la lista nueva ya en el aparato, no se entra.
    var cajaSinPermiso by remember { mutableStateOf(false) }
    val abrirCaja: (cerrarAntes: () -> Unit) -> Unit = { cerrarAntes ->
        if (viewModel.puedeOperarCajon) {
            cerrarAntes()
            showCashDrawer = true
        } else {
            cajaSinPermiso = true
        }
    }
    val closeAllOverlays = {
        showVenueSwitcher = false
        showTimeClock = false
        showArticles = false
        showCustomers = false
        showLogWaste = false
        showPendingWaste = false
        showReports = false
        showOrders = false
        showOnlineOrders = false
        ordersInitialStatusFilter = null
        showCashDrawer = false
        showEndOfDay = false
        showEstimates = false
        ajustesAbiertos = false
        ajustesEn = null
        showSupport = false
        showChangeMode = false
        showAreaTicketDelivery = false
        showKDS = false
        showPreparationService = false
    }

    LaunchedEffect(moreTabReselectionTick) {
        if (moreTabReselectionTick > 0) {
            closeAllOverlays()
        }
    }

    // «Ver» del banner de «Pedidos en línea»: el NavGraph nos trajo a «Más»; aquí se abre la bandeja y se atiende la solicitud.
    // Siempre se atiende (aun sin permiso) para que la bandera no se quede prendida.
    val bandejaSolicitada by viewModel.bandejaSolicitada.collectAsState()
    val pedidosEnLineaPendientes by viewModel.pedidosEnLineaPendientes.collectAsState()
    val foliosPorPagar by viewModel.foliosPorPagar.collectAsState()
    val tarjetasPorAbrir by viewModel.tarjetasPorAbrir.collectAsState()
    val alLlegar by viewModel.alLlegar.collectAsState()
    val hayPedidosEnLineaAbiertos by viewModel.hayPedidosEnLineaAbiertos.collectAsState()
    val hayRepartoPorCobrarGuardado by viewModel.hayRepartoPorCobrarGuardado.collectAsState()
    // «Ver» con un alta guardándose espera: abrir la bandeja cerraría el formulario y su aviso (hz:94a235df:D4).
    val guardandoAlta by com.avoqado.pos.bloqueo.PantallaDelPos.guardandoAlta.collectAsState()
    LaunchedEffect(bandejaSolicitada, guardandoAlta) {
        if (bandejaSolicitada && !guardandoAlta) {
            if (com.avoqado.pos.onlineorders.presentation.debeAbrirBandeja(true, viewModel.entradaPedidosEnLinea)) {
                closeAllOverlays()
                showOnlineOrders = true
            }
            viewModel.bandejaAtendida()
        }
    }

    // Get real version from PackageManager
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val versionName = remember {
        try {
            val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            "Versión ${pInfo.versionName} (${PackageInfoCompat.getLongVersionCode(pInfo)})"
        } catch (_: PackageManager.NameNotFoundException) {
            "Avoqado v1.0.0"
        }
    }
    val adaptive = AvoqadoTheme.adaptive
    val lowDensityTabletFallback = configuration.densityDpi in 1..220 &&
        adaptive.sizeClass != AvoqadoAdaptiveSizeClass.Compact &&
        (!adaptive.isPortrait || configuration.screenWidthDp <= 900)
    val isSmallTablet = configuration.screenWidthDp >= 600 && lowDensityTabletFallback
    val denseMenu = adaptive.isAggressiveCompact

    // «Personalizar menú» ya no es decorativo: lo que el comerciante esconda aquí desaparece de
    // verdad del menú. Se lee en cada recomposición para que el cambio se vea al cerrar la hoja.
    val contextoDelMenu = LocalContext.current
    // 🔴 `SharedPreferences` no avisa cuando cambia, así que el menú no se entera solo de lo que
    // acaba de guardar la hoja de personalizar: sin esto hay que reiniciar la app para ver el
    // cambio (medido en una Sunmi OrderPAD 3 el 2026-09-18). Este contador sube al cerrarla y
    // fuerza la relectura.
    var revisionDelMenu by remember { mutableIntStateOf(0) }
    val visible: (String) -> Boolean = { clave ->
        @Suppress("UNUSED_EXPRESSION") revisionDelMenu
        PreferenciasDelMenu.visible(contextoDelMenu, clave)
    }

    // Cuántas columnas de grupos caben. Se calcula aquí arriba porque el ANCHO del contenedor
    // depende de ello: con el tope fijo de 600 dp, tres columnas quedaban en ~190 dp cada una y
    // el texto se partía a media palabra («Presupuest/os»).
    val columnasDelMenu = when (adaptive.sizeClass) {
        AvoqadoAdaptiveSizeClass.Expanded -> 3
        AvoqadoAdaptiveSizeClass.Medium -> 2
        AvoqadoAdaptiveSizeClass.Compact -> 1
    }
    val screenPadding = when {
        denseMenu -> AvoqadoTheme.spacing.sm
        isSmallTablet -> AvoqadoTheme.spacing.md
        else -> AvoqadoTheme.spacing.lg
    }
    val headerTitleStyle = when {
        denseMenu || isSmallTablet -> MaterialTheme.typography.headlineLarge
        else -> MaterialTheme.typography.displayMedium
    }
    val venueNameStyle = if (denseMenu) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium
    val sectionGap = when {
        denseMenu -> AvoqadoTheme.spacing.lg
        isSmallTablet -> AvoqadoTheme.spacing.xl
        else -> AvoqadoTheme.spacing.xxl
    }

    // hz:ddb06eb6:D6: girar no cierra estas pantallas (su bandera vive en el ViewModel). Las que piden permiso se vuelven a revisar
    // aquí: al rehacerse o volver no hay toque que lo haga.
    if (showArticles && !viewModel.canAccessArticles) showArticles = false
    if (showReports && !viewModel.canAccessReports && !viewModel.puedeVerVentasDeHoy) showReports = false
    if (showKDS && !viewModel.canAccessKDS) showKDS = false

    // hz:f12ba928:D2: estas pantallas se pintan ENCIMA del menú, que sigue vivo abajo. Tapan los toques, pero Tab llegaba a sus botones
    // y Enter oprimía «Cerrar sesión» sobre un corte abierto. Es función para que el foco lo lea en vivo: el renglón que abrió la
    // pantalla también lo suelta. Una pantalla nueva que se pinte encima se agrega aquí (las de `zIndex` las cuida una prueba).
    val hayPantallaEncima = {
        showArticles || showLogWaste || showPendingWaste || showCustomers || showReports || showOrders || showOnlineOrders ||
            showCashDrawer || showEndOfDay || showEstimates || showSupport || showPreparationService || showKDS ||
            showAreaTicketDelivery || ajustesAbiertos
    }

    // hz:94a235df:D12: sin esto «Atrás» brincaba a la pestaña de inicio. Una pantalla nueva que «Más» ponga encima va en las dos listas.
    AtrasCierraLoDeEncima(
        hayAlgo = showArticles || showCustomers || showReports || showOrders || showOnlineOrders || showCashDrawer || showEndOfDay ||
            showEstimates || showSupport || showPreparationService || showKDS || showAreaTicketDelivery,
    ) {
        showArticles = false; showCustomers = false; showReports = false; showOrders = false; showOnlineOrders = false
        showCashDrawer = false; showEndOfDay = false; showEstimates = false; showSupport = false; showPreparationService = false
        showKDS = false; showAreaTicketDelivery = false
    }

    Box(modifier = Modifier.fillMaxSize()) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
    // Columna de contenido acotada y centrada — espejo de iOS
    // (`MoreMenuView.maxContentWidth = 600`). Sin esto, en tablet horizontal
    // la fila se estira ~2000px y el chevron acaba a media pantalla del texto.
    Column(
        modifier = Modifier
            .testTag("menu-de-mas")
            // Sólo APAGA: escribir `true` le ganaría a cada botón, que suelta el foco solo al usar el dedo.
            .focusProperties { if (hayPantallaEncima()) canFocus = false }
            .widthIn(max = RepartoDeGrupos.anchoMaximoDp(columnasDelMenu).dp)
            .fillMaxWidth()
            .padding(screenPadding),
    ) {
        // Header (matching iOS: "Más" title + venue subtitle)
        Text(
            text = "Más",
            style = headerTitleStyle,
        )
        Text(
            text = venueName,
            style = venueNameStyle,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(modifier = Modifier.height(if (denseMenu) AvoqadoTheme.spacing.sm else AvoqadoTheme.spacing.lg))

        // Identidad de la sesión: quién está adentro y con qué rol.
        //
        // Va PRIMERO, antes de Sucursal y Modo, porque es el contexto más grande
        // de los tres: sucursal y modo sólo significan algo una vez que sabes con
        // qué cuenta los estás mirando. Antes esta pantalla no lo decía en ningún
        // lado, así que una sesión de CASHIER olvidada de unas pruebas se veía
        // idéntica a la del dueño — y el menú recortado por rol parecía una app
        // rota, no un permiso.
        IdentityCard(
            name = viewModel.userDisplayName,
            email = viewModel.userEmail,
            roleLabel = roleLabel,
            dense = denseMenu,
            onSwitchUser = { showSwitchUser = true },
            onLogout = onLogout,
        )

        Spacer(modifier = Modifier.height(if (denseMenu) AvoqadoTheme.spacing.xs else AvoqadoTheme.spacing.sm))

        // El selector legacy Estándar/Reservas ya NO existe: "Reservas" es una
        // opción más del ÚNICO selector de modo (ChangeModeSheet) — antes había
        // dos "Modo" desincronizados en esta pantalla.

        if (isSmallTablet) {
            // Tablet chica de baja densidad: Sucursal y Modo comparten renglón
            // para no comerse el alto. Mismo lenguaje visual que la variante
            // apilada — sólo cambia el acomodo, no la piel.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Card(
                    modifier = Modifier
                        .weight(if (valorVales != null) 0.45f else 0.65f)
                        .clickable(enabled = (viewModel.hasMultipleVenues || viewModel.conPinNoCambiaDeSucursal) && !isSwitching) {
                            tocarSucursal()
                        },
                    shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Outlined.Business,
                                contentDescription = null,
                                modifier = Modifier.size(AvoqadoTheme.dimensions.iconMedium),
                                tint = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = AvoqadoTheme.spacing.sm),
                        ) {
                            Text(
                                text = "Sucursal",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = venueName,
                                style = MaterialTheme.typography.titleSmall,
                            )
                        }
                        if (isSwitching) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Icon(
                                Icons.Outlined.ChevronRight,
                                contentDescription = null,
                                modifier = Modifier.size(AvoqadoTheme.dimensions.iconMedium),
                                tint = MaterialTheme.colorScheme.outlineVariant,
                            )
                        }
                    }
                }

                Card(
                    modifier = Modifier
                        .weight(if (valorVales != null) 0.25f else 0.35f)
                        .clickable { showChangeMode = true },
                    shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                posModeIcon(currentMode),
                                contentDescription = null,
                                modifier = Modifier.size(AvoqadoTheme.dimensions.iconMedium),
                                tint = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = AvoqadoTheme.spacing.sm),
                        ) {
                            Text(
                                text = "Modo",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = currentMode.displayName,
                                style = MaterialTheme.typography.titleSmall,
                            )
                        }
                        Icon(
                            Icons.Outlined.KeyboardArrowDown,
                            contentDescription = null,
                            modifier = Modifier.size(AvoqadoTheme.dimensions.iconMedium),
                            tint = MaterialTheme.colorScheme.outlineVariant,
                        )
                    }
                }
                if (valorVales != null) {
                    TarjetaValesCompacta(
                        modifier = Modifier
                            .weight(0.30f)
                            .alpha(if (puedeCambiarVales) 1f else 0.5f),
                        value = valorVales,
                        hint = avisoVales,
                        enabled = puedeCambiarVales,
                        onClick = { papelDelAparato?.abrirDesdeMas() },
                    )
                }
            }
        } else {
            // Venue Card (matching iOS: "Sucursal" + venue name + chevron).
            // Va ARRIBA del modo: la sucursal es el contexto grande y el modo un
            // ajuste dentro de ella. Mismo orden en iOS.
            HeaderCard(
                icon = Icons.Outlined.Business,
                label = "Sucursal",
                value = venueName,
                hint = if (viewModel.hasMultipleVenues) "Toca para cambiar" else null,
                dense = denseMenu,
                enabled = (viewModel.hasMultipleVenues || viewModel.conPinNoCambiaDeSucursal) && !isSwitching,
                onClick = tocarSucursal,
                trailing = {
                    if (isSwitching) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Icon(
                            Icons.Outlined.ChevronRight,
                            contentDescription = null,
                            modifier = Modifier.size(AvoqadoTheme.dimensions.iconMedium),
                            tint = MaterialTheme.colorScheme.outlineVariant,
                        )
                    }
                },
            )

            Spacer(modifier = Modifier.height(if (denseMenu) AvoqadoTheme.spacing.xs else AvoqadoTheme.spacing.sm))

            // El modo deja de ser texto suelto: misma tarjeta que Sucursal, para
            // que se lea como lo que es — un ajuste tocable, no un rótulo.
            HeaderCard(
                icon = posModeIcon(currentMode),
                label = "Modo",
                value = currentMode.displayName,
                hint = null,
                dense = denseMenu,
                enabled = true,
                onClick = { showChangeMode = true },
                trailing = {
                    Icon(
                        Icons.Outlined.KeyboardArrowDown,
                        contentDescription = null,
                        modifier = Modifier.size(AvoqadoTheme.dimensions.iconMedium),
                        tint = MaterialTheme.colorScheme.outlineVariant,
                    )
                },
            )

            if (valorVales != null) {
                Spacer(modifier = Modifier.height(if (denseMenu) AvoqadoTheme.spacing.xs else AvoqadoTheme.spacing.sm))
                Box(modifier = Modifier.alpha(if (puedeCambiarVales) 1f else 0.5f)) {
                    HeaderCard(
                        icon = Icons.Outlined.ConfirmationNumber,
                        label = "Vales",
                        value = valorVales,
                        hint = avisoVales,
                        dense = denseMenu,
                        enabled = puedeCambiarVales,
                        onClick = { papelDelAparato?.abrirDesdeMas() },
                        trailing = {
                            Icon(
                                Icons.Outlined.ChevronRight,
                                contentDescription = null,
                                modifier = Modifier.size(AvoqadoTheme.dimensions.iconMedium),
                                tint = MaterialTheme.colorScheme.outlineVariant,
                            )
                        },
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(sectionGap))

        // Los dos ajustes del aparato que se buscan a media jornada: abren «Ajustes» directo en su página. El título es el de
        // su sección en Ajustes, donde viven los dos («Este aparato» allá es Modo, Personalizar menú y Esconder barras).
        MenuSection(
            title = SeccionDeAjustes.HARDWARE.titulo,
            dense = denseMenu,
            entries = listOf(
                MenuEntry(
                    icon = Icons.Outlined.Print,
                    label = "Impresoras y cajón",
                    subtitle = "Tickets, comandas y cajón de dinero",
                    onClick = { abrirAjustes(IdsDeAjustes.IMPRESORAS) },
                ),
                MenuEntry(
                    icon = Icons.Outlined.Monitor,
                    label = "Pantalla del cliente",
                    subtitle = if (customerDisplayDetected) "Detectada" else "No detectada",
                    onClick = { abrirAjustes(IdsDeAjustes.PANTALLA_DEL_CLIENTE) },
                ),
            ),
        )

        // Los grupos se arman como DATOS y no como Composables sueltos: así el
        // filtrado por rol/plan decide la MEMBRESÍA de cada tarjeta. Un grupo que
        // se queda sin filas no pinta encabezado ni tarjeta vacía, y cada fila
        // sabe si es la última — el divisor no se dibuja al ras del borde.
        // El orden y los nombres de grupo se espejan en iOS (`MainTabView.swift`).
        // 🔴 Reagrupado el 2026-09-18 por el trabajo de orden del menú.
        //
        // Antes eran 24 entradas en Operación / Catálogo / Ajustes / Hardware, donde «Ajustes»
        // se había vuelto cajón de sastre: convivían Permisos, PIN, Propinas, Personalizar menú,
        // Complementos y Atención al cliente. Ahora los grupos se llaman por el TRABAJO que
        // hace quien los abre, y lo que no es trabajo diario bajó a la pantalla de Ajustes.
        //
        // 🔴 Lo que se RETIRÓ, y por qué (no volver a agregarlo sin que funcione):
        //   · `Permisos` y `Configuración PIN` abrían un aviso de «estará disponible
        //     próximamente». Un renglón con chevron que no lleva a ningún lado.
        //   · `Complementos` ofrecía activar 8 funciones —4 de pago— escribiendo un booleano
        //     en las preferencias del aparato que ningún otro archivo lee, sin consultar el
        //     plan ni el servidor. El sistema real de activación es Module/VenueModule.
        //   · `Personalizar menú` guardaba 11 preferencias que tampoco consume nadie.
        // El módulo `addons/` sigue en el repo: sólo se le quitó la puerta, para no borrar trabajo
        // que quizá se conecte después. «Personalizar menú» volvió como página de Ajustes
        // (`CustomizeMenuContent`), ya leída por `PreferenciasDelMenu`.
        //
        // El orden y los nombres de grupo se espejan en iOS (`MainTabView.swift`).
        val ventasYClientes = buildList {
            if (visible(PreferenciasDelMenu.PEDIDOS)) add(
                MenuEntry(
                    icon = Icons.AutoMirrored.Outlined.ReceiptLong,
                    label = "Cuentas",
                    onClick = {
                        // Botón normal: sin filtro, igual que siempre (Task 7b).
                        ordersInitialStatusFilter = null
                        showOrders = true
                    },
                ),
            )
            // «Pedidos en línea»: por `orders:read`, NO por plan (R14). Sin plan y sin pedidos abiertos se queda a la vista
            // con su candado (teaser); `hayPedidosEnLineaAbiertos` se lee aquí para que el menú se repinte al cambiar.
            @Suppress("UNUSED_EXPRESSION") hayPedidosEnLineaAbiertos
            @Suppress("UNUSED_EXPRESSION") hayRepartoPorCobrarGuardado
            when (viewModel.entradaPedidosEnLinea) {
                com.avoqado.pos.onlineorders.presentation.EntradaPedidosEnLinea.ABIERTA -> add(
                    MenuEntry(
                        icon = Icons.Outlined.ShoppingBag,
                        label = com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea.MENU,
                        badgeCount = com.avoqado.pos.onlineorders.presentation.numeroDelMenu(pedidosEnLineaPendientes.size, foliosPorPagar, tarjetasPorAbrir.size, alLlegar = alLlegar),
                        onClick = { showOnlineOrders = true },
                    ),
                )
                com.avoqado.pos.onlineorders.presentation.EntradaPedidosEnLinea.TEASER -> add(
                    MenuEntry(
                        icon = Icons.Outlined.ShoppingBag,
                        label = com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea.MENU,
                        subtitle = com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea.teaserPlan(viewModel.pedidosEnLineaTierLabel),
                        tierBadgeLabel = viewModel.pedidosEnLineaTierLabel,
                        tierBadgeTier = viewModel.pedidosEnLineaTier,
                        onClick = { showOnlineOrders = true },
                    ),
                )
                com.avoqado.pos.onlineorders.presentation.EntradaPedidosEnLinea.OCULTA -> Unit
            }
            if (viewModel.canAccessArticles && visible(PreferenciasDelMenu.ARTICULOS)) {
                add(
                    MenuEntry(
                        icon = Icons.Outlined.LocalOffer,
                        label = "Catálogo",
                        onClick = { showArticles = true },
                    ),
                )
            }
            if (visible(PreferenciasDelMenu.CLIENTES)) add(
                MenuEntry(
                    icon = Icons.Outlined.People,
                    label = "Clientes",
                    onClick = { showCustomers = true },
                ),
            )
            if (visible(PreferenciasDelMenu.PRESUPUESTOS)) add(
                MenuEntry(
                    icon = Icons.Outlined.RequestQuote,
                    label = "Presupuestos",
                    onClick = { showEstimates = true },
                ),
            )
        }

        val agenda = buildList {
            if (viewModel.reservationsEnabled) {
                add(
                    MenuEntry(
                        icon = Icons.Outlined.HourglassEmpty,
                        label = "Lista de espera",
                        onClick = onOpenWaitlist,
                    ),
                )
                // Fase 8 — sólo para quien de verdad da clases. Un instructor sin este
                // permiso no ve la entrada; con él ve SU clase y nada más.
                if (viewModel.canSeeMyClass) {
                    add(
                        MenuEntry(
                            icon = Icons.Outlined.Groups,
                            label = "Mi clase ahora",
                            onClick = onOpenMyClass,
                        ),
                    )
                }
            } else {
                // Teaser visible: la entrada se queda descubrible con el badge del tier cuando
                // el plan no trae RESERVATIONS, y al tocarla abre el upsell. Se llama
                // «Reservaciones» y no «Activar reservas» a propósito: el nombre del destino no
                // debe cambiar al contratarlo, o quien ya aprendió dónde estaba lo pierde.
                add(
                    MenuEntry(
                        icon = Icons.Outlined.CalendarMonth,
                        label = "Reservaciones",
                        subtitle = if (viewModel.reservationsRequireUpgrade) {
                            textoDePlan(viewModel.reservationsTierLabel) { "Incluido en el Plan $it" }
                        } else {
                            "Permite recibir reservas"
                        },
                        tierBadgeLabel = if (viewModel.reservationsRequireUpgrade) {
                            viewModel.reservationsTierLabel
                        } else {
                            null
                        },
                        tierBadgeTier = viewModel.reservationsTier,
                        onClick = onActivateReservations,
                    ),
                )
            }
        }

        val controlDiario = buildList {
            // Varias cajas (Task 17): «Caja» y «Cierre del día» por separado; en «Ninguna», sólo «Cierre del día» (ver EntradasDeCaja).
            if (entradasDeCaja.caja && visible(PreferenciasDelMenu.CAJA)) {
                add(
                    MenuEntry(
                        icon = Icons.Outlined.Payments,
                        label = "Caja",
                        onClick = { abrirCaja {} },
                    ),
                )
            }
            if (entradasDeCaja.cierreDelDia && visible(PreferenciasDelMenu.CAJA)) {
                add(
                    MenuEntry(
                        icon = Icons.AutoMirrored.Outlined.FactCheck,
                        label = "Cierre del día",
                        // Codex 4c r3 #2: se decide AL TOCAR con la regla de «Caja»: si al puesto le quitaron la caja con «Más» abierto,
                        // sale el mismo aviso y no entra al cierre.
                        onClick = { if (viewModel.puedeOperarCajon) showEndOfDay = true else cajaSinPermiso = true },
                    ),
                )
            }
            if ((viewModel.canAccessReports || viewModel.puedeVerVentasDeHoy) && visible(PreferenciasDelMenu.INFORMES)) {
                add(
                    MenuEntry(
                        icon = Icons.Outlined.BarChart,
                        label = if (viewModel.canAccessReports) "Informes" else "Ventas de hoy",
                        onClick = { showReports = true },
                    ),
                )
            }
            if (visible(PreferenciasDelMenu.RELOJ_CHECADOR)) add(
                MenuEntry(
                    icon = Icons.Outlined.Schedule,
                    label = "Reloj checador",
                    onClick = { showTimeClock = true },
                ),
            )
            // Spec §5: por PERMISO. Sin él se ve apagada y dice a quién pedírselo; con el plan
            // bloqueado sigue encendida y dice qué plan la incluye. Mismo lugar y textos en iOS.
            // Permisos 4e-4 (hz:1c2e2347:D7): o con el PIN de un gerente, si lo tienen prendido.
            val merma = entradaDeMerma(
                puedeRegistrar = viewModel.muestraRegistrarMerma(pinDeGerentePrendido),
                bloqueadaPorPlan = viewModel.currentVenueId?.let { it in mermaBloqueada } == true,
                plan = viewModel.mermaTierLabel,
            )
            add(
                MenuEntry(
                    icon = Icons.Outlined.DeleteSweep,
                    label = TextosMerma.TITULO,
                    subtitle = merma.subtitulo,
                    tierBadgeLabel = merma.insignia,
                    tierBadgeTier = viewModel.mermaTier,
                    enabled = merma.habilitada,
                    onClick = { showLogWaste = true },
                ),
            )
            // Sólo cuando hay algo: lo que la cola todavía guarda en este aparato (spec §5).
            if (mermasPorSubir > 0) {
                add(
                    MenuEntry(
                        icon = Icons.Outlined.CloudUpload,
                        label = TextosMerma.POR_SUBIR_TITULO,
                        subtitle = TextosMerma.POR_SUBIR_CONTADOR.replace("{n}", mermasPorSubir.toString()),
                        onClick = { showPendingWaste = true },
                    ),
                )
            }
        }

        // Este grupo sólo lo ve el aparato que hace ese trabajo: en el iPhone de mostrador de
        // una cafetería no pinta nada, porque `canAccessKDS` y las entregas por área se filtran.
        val preparacionYEntrega = buildList {
            add(MenuEntry(icon = Icons.Outlined.LocalFireDepartment, label = "Servicio y entregas",
                subtitle = "Liberar productos y confirmar la entrega · ${viewModel.cocinaTierLabel}",
                onClick = { showPreparationService = true }))
            if (viewModel.canAccessKDS && visible(PreferenciasDelMenu.PANTALLA_DE_COCINA)) {
                add(
                    MenuEntry(
                        icon = Icons.Outlined.LocalFireDepartment,
                        label = "Pantalla de cocina",
                        onClick = { showKDS = true },
                    ),
                )
            }
            add(
                MenuEntry(
                    icon = Icons.Outlined.QrCodeScanner,
                    label = "Entregas por área",
                    subtitle = "Revisar papel o escanear comprobante pagado",
                    onClick = { showAreaTicketDelivery = true },
                ),
            )
        }

        // Sólo en WINDOWS: los renglones que pone la raíz del escritorio (hz:a5fa2439:D2). En ANDROID nadie los provee.
        val esEscritorio = com.avoqado.pos.designsystem.components.LocalEsEscritorio.current
        val renglonesDelEscritorio = LocalRenglonesDeEscritorio.current
        val delEscritorio = if (esEscritorio && renglonesDelEscritorio != null) renglonesDelEscritorio() else emptyList()
        val sistema = listOf(
            MenuEntry(
                icon = Icons.Outlined.Tune,
                label = "Ajustes",
                subtitle = "Cobro · Hardware · Este aparato",
                onClick = { abrirAjustes(null) },
            ),
            MenuEntry(
                icon = Icons.AutoMirrored.Outlined.HelpOutline,
                label = "Atención al cliente",
                onClick = { showSupport = true },
            ),
        ).filter { it.label != "Atención al cliente" || visible(PreferenciasDelMenu.ATENCION_AL_CLIENTE) } +
            delEscritorio.map { MenuEntry(icon = it.icono, label = it.titulo, onClick = it.alTocar, subtitle = it.valor) }

        // El menú era UNA tira en todos los anchos: en una tablet de 1920 px eso dejaba más de la
        // mitad de la pantalla en blanco y obligaba a tres arrastres para llegar al final. Ahora
        // el ancho decide cuántas columnas caben, y `RepartoDeGrupos` conserva el orden de lectura
        // para que nadie pierda dónde estaba una función al cambiar de aparato.
        val grupos = listOf<Pair<String?, List<MenuEntry>>>(
            "Ventas y clientes" to ventasYClientes,
            "Agenda" to agenda,
            "Control diario" to controlDiario,
            "Preparación y entrega" to preparacionYEntrega,
            null to sistema,
        ).filter { it.second.isNotEmpty() }

        if (columnasDelMenu <= 1 || grupos.size <= 1) {
            grupos.forEach { (titulo, entradas) ->
                MenuSection(title = titulo, entries = entradas, dense = denseMenu)
            }
        } else {
            val reparto = RepartoDeGrupos.repartir(grupos.map { it.second.size }, columnasDelMenu)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg),
            ) {
                reparto.forEach { indicesDeLaColumna ->
                    Column(modifier = Modifier.weight(1f)) {
                        indicesDeLaColumna.forEach { indice ->
                            val (titulo, entradas) = grupos[indice]
                            MenuSection(title = titulo, entries = entradas, dense = denseMenu)
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(sectionGap))

        // Cambiar usuario y Cerrar sesión SUBIERON a la tarjeta de identidad (decisión del
        // founder, 2026-08-29): estaban al final de una lista de treinta ajustes, y son
        // justamente las acciones sobre la identidad que esa tarjeta muestra. Aquí abajo ya no
        // queda nada de sesión — sólo la versión.

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

        // Version (matching iOS: real version from bundle)
        Text(
            text = versionName,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )
    } // end columna de contenido acotada
    } // end columna con scroll

    // Articles Fullscreen Overlay (inside Box, stacks over the Column)
    if (showArticles) {
        val overlayInteraction = remember { MutableInteractionSource() }
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(10f)
                .background(MaterialTheme.colorScheme.surface)
                .clickable(
                    interactionSource = overlayInteraction,
                    indication = null,
                    onClick = {},
                ),
        ) {
            val isTablet = maxWidth >= 600.dp
            ArticlesScreen(
                isTablet = isTablet,
                onDismiss = { showArticles = false },
            )
        }
    }

    // Registrar merma — pantalla completa, como Artículos y Clientes.
    if (showLogWaste) {
        val overlayInteraction = remember { MutableInteractionSource() }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(10f)
                .background(MaterialTheme.colorScheme.surface)
                .clickable(
                    interactionSource = overlayInteraction,
                    indication = null,
                    onClick = {},
                ),
        ) {
            // Una apertura nueva cada vez que se muestra (este estado no sobrevive a salir de «Más»).
            val idApertura = rememberSaveable { System.nanoTime() }
            LogWasteScreen(onDismiss = { showLogWaste = false }, idApertura = idApertura)
        }
    }

    // Mermas por subir — pantalla completa, igual que Registrar merma.
    if (showPendingWaste) {
        val overlayInteraction = remember { MutableInteractionSource() }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(10f)
                .background(MaterialTheme.colorScheme.surface)
                .clickable(
                    interactionSource = overlayInteraction,
                    indication = null,
                    onClick = {},
                ),
        ) {
            PendingWasteScreen(onDismiss = { showPendingWaste = false })
        }
    }

    // Customers Fullscreen Overlay
    if (showCustomers) {
        val overlayInteraction = remember { MutableInteractionSource() }
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(10f)
                .background(MaterialTheme.colorScheme.surface)
                .clickable(
                    interactionSource = overlayInteraction,
                    indication = null,
                    onClick = {},
                ),
        ) {
            val isTablet = maxWidth >= 600.dp
            CustomersScreen(
                isTablet = isTablet,
                onDismiss = { showCustomers = false },
            )
        }
    }

    // Reports Fullscreen Overlay
    if (showReports) {
        val overlayInteraction = remember { MutableInteractionSource() }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(10f)
                .background(MaterialTheme.colorScheme.surface)
                .clickable(
                    interactionSource = overlayInteraction,
                    indication = null,
                    onClick = {},
                ),
        ) {
            if (viewModel.canAccessReports) ReportsScreen(onDismiss = { showReports = false })
            else VentasDeHoyScreen(onDismiss = { showReports = false })
        }
    }

    // Orders Fullscreen Overlay
    if (showOrders) {
        val overlayInteraction = remember { MutableInteractionSource() }
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(10f)
                .background(MaterialTheme.colorScheme.surface)
                .clickable(
                    interactionSource = overlayInteraction,
                    indication = null,
                    onClick = {},
                ),
        ) {
            val isTablet = maxWidth >= 600.dp
            OrdersScreen(
                isTablet = isTablet,
                onDismiss = { showOrders = false },
                initialStatusFilter = ordersInitialStatusFilter,
            )
        }
    }

    // Pedidos en línea Fullscreen Overlay
    if (showOnlineOrders) {
        val overlayInteraction = remember { MutableInteractionSource() }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(10f)
                .background(MaterialTheme.colorScheme.surface)
                .clickable(
                    interactionSource = overlayInteraction,
                    indication = null,
                    onClick = {},
                ),
        ) {
            com.avoqado.pos.onlineorders.presentation.OnlineOrdersScreen(
                onDismiss = { showOnlineOrders = false },
                planRequerido = viewModel.pedidosEnLineaTierLabel,
            )
        }
    }

    // Cash Drawer Fullscreen Overlay. El permiso también aquí: al restaurar la pestaña o girar no hay toque que lo revise.
    // Se apaga la bandera (no sólo se esconde): con ella prendida el menú se queda sin teclado.
    if (showCashDrawer && !viewModel.puedeOperarCajon) showCashDrawer = false
    if (showCashDrawer) {
        val overlayInteraction = remember { MutableInteractionSource() }
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(10f)
                .background(MaterialTheme.colorScheme.surface)
                .clickable(
                    interactionSource = overlayInteraction,
                    indication = null,
                    onClick = {},
                ),
        ) {
            val isTablet = maxWidth >= 600.dp
            CashDrawerScreen(
                isTablet = isTablet,
                onDismiss = { showCashDrawer = false },
            )
        }
    }
    // End of Day ("Cierre del día") Fullscreen Overlay. El mismo candado que «Caja»: al girar o volver no hay toque que lo revise.
    if (showEndOfDay && !viewModel.puedeOperarCajon) showEndOfDay = false
    if (showEndOfDay) {
        val eodInteraction = remember { MutableInteractionSource() }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(10f)
                .background(MaterialTheme.colorScheme.surface)
                .clickable(
                    interactionSource = eodInteraction,
                    indication = null,
                    onClick = {},
                ),
        ) {
            com.avoqado.pos.cashdrawer.presentation.EndOfDayScreen(
                onDismiss = { showEndOfDay = false },
                // Los tres overlays ya existen como hermanos de éste — no hace falta
                // navegación nueva, sólo cerrar "Cierre del día" y abrir el destino real.
                onVerCuentasAbiertas = {
                    showEndOfDay = false
                    // Task 7b: llega YA filtrada a "abiertas" — antes abría en "Todos".
                    ordersInitialStatusFilter = OPEN_ORDERS_STATUS_FILTER
                    showOrders = true
                },
                onIrACaja = { abrirCaja { showEndOfDay = false } },
                onIrAChecador = {
                    showEndOfDay = false
                    showTimeClock = true
                },
            )
        }
    }
    // Estimates Fullscreen Overlay
    if (showEstimates) {
        val overlayInteraction = remember { MutableInteractionSource() }
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(10f)
                .background(MaterialTheme.colorScheme.surface)
                .clickable(
                    interactionSource = overlayInteraction,
                    indication = null,
                    onClick = {},
                ),
        ) {
            val isTablet = maxWidth >= 600.dp
            EstimatesScreen(
                isTablet = isTablet,
                onDismiss = { showEstimates = false },
            )
        }
    }

    // Support Fullscreen Overlay
    if (showSupport) {
        val overlayInteraction = remember { MutableInteractionSource() }
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(10f)
                .background(MaterialTheme.colorScheme.surface)
                .clickable(
                    interactionSource = overlayInteraction,
                    indication = null,
                    onClick = {},
                ),
        ) {
            val isTablet = maxWidth >= 600.dp
            SupportScreen(
                isTablet = isTablet,
                onDismiss = { showSupport = false },
            )
        }
    }

    if (showPreparationService) com.avoqado.pos.kds.presentation.PreparationServiceScreen(
        onDismiss = { showPreparationService = false })

    // KDS Fullscreen Overlay
    if (showKDS) {
        val overlayInteraction = remember { MutableInteractionSource() }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(10f)
                .background(MaterialTheme.colorScheme.surface)
                .clickable(
                    interactionSource = overlayInteraction,
                    indication = null,
                    onClick = {},
                ),
        ) {
            KDSScreen(onDismiss = { showKDS = false })
        }
    }

    } // end Box

    // «Ajustes» en dos columnas: tapa las pestañas; Atrás (ANDROID) y Esc (WINDOWS) suben un nivel. Cada página es el cuerpo
    // de la hoja que la abría antes, sin su cabecera (la pone Ajustes).
    if (ajustesAbiertos) {
        val impresorasGuardadas by viewModel.printerService.savedPrinters.collectAsState()
        val configDeImpresion by viewModel.printConfigRepository.config.collectAsState()
        val bloqueoDePantalla by viewModel.bloqueoDePantalla.collectAsState()
        val delAparato = com.avoqado.pos.settings.domain.LocalAjustesDelAparato.current
        val cambiarDelAparato: ((com.avoqado.pos.settings.domain.AjustesDelAparato) -> com.avoqado.pos.settings.domain.AjustesDelAparato) -> Unit =
            { cambio -> viewModel.preferenciasDelAparato?.cambiar(cambio) }
        val delAparatoNoSeGuardo = viewModel.preferenciasDelAparato?.noSeGuardo?.collectAsState()?.value == true
        val contexto = ContextoDeAjustes(
            esEscritorio = com.avoqado.pos.designsystem.components.LocalEsEscritorio.current,
            // Las ligas «sólo para quien administra» siguen por puesto (hz:5fad4f26:D3 separó este candado del de crear productos).
            esAdministrador = viewModel.seesAdminPanelLinks,
            puedeConfigurarMaquina = viewModel.puedeConfigurarMaquina,
            venueSlug = viewModel.venueSlug,
            impresorasGuardadas = impresorasGuardadas.size,
            rolesDeImpresoras = impresorasGuardadas.flatMap { it.roles }.toSet(),
            // Lo mismo que decide qué enseña «Impresoras y cajón» (ListaDeImpresoras).
            hayOtrasImpresoras = com.avoqado.pos.printing.presentation.otrasDeEstaCaja(impresorasGuardadas).isNotEmpty(),
            hayImpresorasDelLocal = com.avoqado.pos.printing.presentation.impresorasDelLocal(configDeImpresion, impresorasGuardadas)
                .isNotEmpty(),
            puedeEditarImpresorasEnElPanel = viewModel.ligaDeImpresorasDelPanel != null,
            pantallaDelClienteDetectada = customerDisplayDetected,
            barrasEscondidas = screenPinned,
            modoActual = currentMode.displayName,
            bloqueoDePantalla = bloqueoDePantalla,
            puedeCambiarBloqueo = viewModel.puedeCambiarBloqueo,
            esTablet = configuration.screenWidthDp >= 600,
            versionDeLaApp = com.avoqado.pos.BuildConfig.VERSION_NAME,
            esSunmi = com.avoqado.pos.settings.ajustes.esSunmi(),
            delAparato = delAparato,
            tieneCamara = remember { com.avoqado.pos.pos.presentation.scanner.hayCamara(context) },
        )
        val contenidos = ContenidosDelPos(
            propinas = DestinoDeAjuste.Pagina(contenido = { c ->
                SetupWizardScreen(onDismiss = c::regresar, mostrarEncabezado = false)
            }),
            impresoras = DestinoDeAjuste.Pagina(contenido = { c ->
                val printConfig by viewModel.printConfigRepository.config.collectAsState()
                val nombreDelAparato by viewModel.nombreDeEsteAparato.collectAsState()
                PaginaDeImpresoras(c, viewModel.printerService, printConfig, nombreDelAparato, viewModel.ligaDeImpresorasDelPanel)
            }),
            pantallaDelCliente = DestinoDeAjuste.Pagina(contenido = { c ->
                val carritoConItems by viewModel.activeCartState.itemCount.collectAsState()
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    CustomerDisplayContent(
                        prefs = viewModel.customerDisplayPrefs,
                        displayState = viewModel.customerDisplayState,
                        displayModePrefs = viewModel.displayModePrefs,
                        kioskPrefs = viewModel.kioskPrefs,
                        ventaEnCurso = carritoConItems > 0,
                        onInvertedChange = { nuevo ->
                            viewModel.cashierDisplayGuard.resetAttempts()
                            viewModel.displayModePrefs.setInverted(nuevo)
                            // findActivity() y no `context as? Activity`: el Context de
                            // Compose viene envuelto, así que el cast daba null y el
                            // interruptor se quedaba sin mover la caja — en silencio.
                            val activity = context.findActivity()
                            if (activity != null) {
                                viewModel.cashierDisplayGuard.enforce(activity)
                            } else {
                                // No puede pasar (esta pantalla vive dentro de MainActivity),
                                // pero si pasara, el ajuste ya quedó guardado y la caja se
                                // colocaría sola en el próximo arranque: se deja rastro en
                                // vez de fallar mudo.
                                Log.w(
                                    "🖥️CashierDisplay",
                                    "Sin Activity detrás del Context: el modo se guardó pero la caja no se movió ahora",
                                )
                            }
                            // Sin toast de éxito a propósito: enforce() relanza MainActivity
                            // en la misma vuelta, así que la composición que lo mostraría
                            // muere antes de pintarlo. La confirmación real es que TODO el
                            // POS aparece en la otra pantalla.
                        },
                        // Después de mover la caja: Ajustes se cierra (lo que antes hacía la hoja al confirmar).
                        onCerrar = c::cerrarAjustes,
                        mostrarEncabezado = false,
                    )
                }
            }),
            modo = DestinoDeAjuste.Pagina(contenido = { c ->
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    ChangeModeContent(
                        posModeManager = viewModel.posModeManager,
                        cambiarModo = viewModel::cambiarModo,
                        reservationsAvailable = viewModel.reservationsEnabled,
                        onListo = c::regresar,
                        mostrarEncabezado = false,
                    )
                }
            }),
            personalizarMenu = DestinoDeAjuste.Pagina(
                contenido = { c -> CustomizeMenuContent(onGuardado = c::regresar, mostrarEncabezado = false) },
                // Lo que hacía el cierre de la hoja: al salir de la página el menú relee lo que se guardó.
                mientrasEstaAbierta = { DisposableEffect(Unit) { onDispose { revisionDelMenu++ } } },
            ),
            esconderBarras = DestinoDeAjuste.Pagina(contenido = {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    ScreenPinningContent(screenPinning = viewModel.screenPinningManager, mostrarEncabezado = false)
                }
            }),
            // Sólo WINDOWS (el catálogo no la ofrece en ANDROID); sin permiso se ve en gris y no se abre.
            maquinaDeEfectivo = DestinoDeAjuste.Pagina(contenido = { c -> PaginaDeLaMaquina(c) }),
            // Bloqueo de pantalla con PIN (hz:5e806e4b): editable con ADMIN_UP; los demás lo ven en gris.
            bloqueoDePantalla = DestinoDeAjuste.Pagina(contenido = {
                com.avoqado.pos.bloqueo.ContenidoDelBloqueoDePantalla(
                    ajuste = bloqueoDePantalla,
                    puedeCambiar = viewModel.puedeCambiarBloqueo,
                    onGuardar = viewModel::guardarBloqueoDePantalla,
                    modifier = Modifier.fillMaxSize(),
                )
            }),
            // Sólo WINDOWS (hz:45c542ef:D1): el lector, activar la caja, registrar y quitar huellas.
            lectorDeHuellas = DestinoDeAjuste.Pagina(contenido = { c -> com.avoqado.pos.dactilar.ajustes.PaginaDelLector(c) }),
            aspecto = DestinoDeAjuste.Pagina(contenido = {
                val opciones = com.avoqado.pos.settings.domain.Aspecto.entries
                com.avoqado.pos.settings.ajustes.PaginaDeOpciones(
                    descripcion = com.avoqado.pos.settings.ajustes.TextosDelAparato.ASPECTO,
                    opciones = opciones.map { it.etiqueta },
                    elegida = opciones.indexOf(delAparato.aspecto),
                    noSeGuardo = delAparatoNoSeGuardo && !contexto.esEscritorio,
                ) { i -> cambiarDelAparato { it.copy(aspecto = opciones[i]) } }
            }),
            ladoDelCarrito = DestinoDeAjuste.Pagina(contenido = {
                com.avoqado.pos.settings.ajustes.PaginaDeOpciones(
                    descripcion = com.avoqado.pos.settings.ajustes.TextosDelAparato.LADO_DEL_CARRITO,
                    opciones = listOf(com.avoqado.pos.settings.ajustes.TextosDelAparato.DERECHA, com.avoqado.pos.settings.ajustes.TextosDelAparato.IZQUIERDA),
                    elegida = if (delAparato.carritoALaIzquierda) 1 else 0,
                    noSeGuardo = delAparatoNoSeGuardo && !contexto.esEscritorio,
                ) { i -> cambiarDelAparato { it.copy(carritoALaIzquierda = i == 1) } }
            }),
            sonidoSinCobro = DestinoDeAjuste.Pagina(contenido = {
                com.avoqado.pos.settings.ajustes.PaginaDeInterruptor(
                    titulo = com.avoqado.pos.settings.ajustes.TextosDelAparato.SONAR,
                    descripcion = com.avoqado.pos.settings.ajustes.TextosDelAparato.SONAR_DESCRIPCION,
                    prendido = delAparato.sonarSiNoSeCobra,
                    noSeGuardo = delAparatoNoSeGuardo && !contexto.esEscritorio,
                ) { _ -> cambiarDelAparato { it.copy(sonarSiNoSeCobra = !it.sonarSiNoSeCobra) } }
            }),
            escanerConCamara = DestinoDeAjuste.Pagina(contenido = {
                com.avoqado.pos.settings.ajustes.PaginaDeInterruptor(
                    titulo = com.avoqado.pos.settings.ajustes.TextosDelAparato.ESCANER,
                    descripcion = com.avoqado.pos.settings.ajustes.TextosDelAparato.ESCANER_DESCRIPCION,
                    prendido = delAparato.escanerConCamara,
                    noSeGuardo = delAparatoNoSeGuardo && !contexto.esEscritorio,
                ) { _ -> cambiarDelAparato { it.copy(escanerConCamara = !it.escanerConCamara) } }
            }),
            actualizarApp = DestinoDeAjuste.Pagina(contenido = {
                com.avoqado.pos.settings.ajustes.PaginaDeActualizar(
                    version = com.avoqado.pos.BuildConfig.VERSION_NAME,
                    esEscritorio = contexto.esEscritorio,
                    esSunmi = contexto.esSunmi,
                ) { url -> runCatching { context.startActivity(com.avoqado.pos.settings.ajustes.intentDeLaTienda(url)) }.isSuccess }
            }),
        )
        VentanaDeAjustes(
            entradas = combinar(catalogoDelPos(contexto, contenidos), entradasDe(FUENTES_DE_AJUSTES)),
            ancha = anchaPara(configuration.screenWidthDp),
            alCerrar = {
                ajustesAbiertos = false
                ajustesEn = null
            },
            abrirEnlace = { url -> runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) } },
            idInicial = ajustesEn,
        )
    }

    if (showAreaTicketDelivery) {
        AreaTicketDeliveryScreen(onDismiss = { showAreaTicketDelivery = false })
    }

    if (cajaSinPermiso) {
        com.avoqado.pos.designsystem.components.AvoqadoDialog(
            title = "Caja",
            description = "Tu puesto ya no puede usar la Caja en este punto de venta. Si la necesitas, pídesela a tu gerente.",
            onDismiss = { cajaSinPermiso = false },
            actionButton = {
                com.avoqado.pos.designsystem.components.PrimaryButton(
                    text = "Entendido",
                    onClick = { cajaSinPermiso = false },
                    fullWidth = true,
                )
            },
        ) {}
    }

    sessionGuardMessage?.let { message ->
        com.avoqado.pos.designsystem.components.AvoqadoDialog(
            title = "Sincronización pendiente",
            description = message,
            onDismiss = viewModel::clearSessionGuard,
            dismissOnClickOutside = false,
            actionButton = {
                com.avoqado.pos.designsystem.components.PrimaryButton(
                    text = "Entendido",
                    onClick = viewModel::clearSessionGuard,
                    fullWidth = true,
                )
            },
        ) {}
    }

    if (explicaElPin) {
        com.avoqado.pos.designsystem.components.AvoqadoDialog(
            title = "Con PIN sólo abres esta sucursal",
            description = "Para cambiar, cierra sesión y entra con tu correo.",
            onDismiss = { explicaElPin = false },
            actionButton = {
                com.avoqado.pos.designsystem.components.PrimaryButton(text = "Entendido", onClick = { explicaElPin = false }, fullWidth = true)
            },
        ) {}
    }

    // Venue Switcher Sheet
    // hz:427d8cf9:D4: «Descartar» soltaba la venta con una parte ya cobrada y quedaba debiendo. Mismo freno que «Cerrar sesión».
    val ventaAMedias = remember(showVenueSwitcher) {
        if (showVenueSwitcher) antesDeCambiarUsuario()?.takeIf { it == VENTA_A_MEDIAS_NO_SE_GUARDA } else null
    }
    if (ventaAMedias != null) {
        AvisoDeVentaAMedias(ventaAMedias) { showVenueSwitcher = false }
    } else if (showVenueSwitcher) {
        val cartItemCount by viewModel.activeCartState.itemCount.collectAsState()
        val cartTotal by viewModel.activeCartState.totalDisplay.collectAsState()

        VenueSwitcherSheet(
            venues = viewModel.venuesList,
            currentVenueId = viewModel.currentVenueId,
            hasCartItems = cartItemCount > 0,
            cartItemCount = cartItemCount,
            cartTotal = cartTotal,
            onVenueSelected = { venue ->
                viewModel.switchVenue(venue, onSwitched = onTabsShouldRefresh)
                showVenueSwitcher = false
            },
            onDismiss = { showVenueSwitcher = false },
        )
    }

    // Time Clock Sheet
    if (showTimeClock) {
        TimeClockSheet(
            repository = viewModel.timeEntryRepository,
            onDismiss = { showTimeClock = false },
        )
    }

    // Cambiar de usuario con PIN: los mismos frenos que en la barra de abajo.
    if (showSwitchUser) {
        CambiarUsuario(
            motivoParaNoCambiar = antesDeCambiarUsuario,
            onEntro = onTabsShouldRefresh,
            onCerrar = { showSwitchUser = false },
            viewModel = viewModel,
        )
    }

    // Change Mode Sheet
    if (showChangeMode) {
        ChangeModeSheet(
            posModeManager = viewModel.posModeManager,
            cambiarModo = viewModel::cambiarModo,
            onDismiss = { showChangeMode = false },
            reservationsAvailable = viewModel.reservationsEnabled,
        )
    }


}

// MARK: - Placeholder Sheet (for unimplemented features)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlaceholderSheet(
    title: String,
    message: String,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = Modifier.anilloDeFoco(),
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        com.avoqado.pos.designsystem.components.ImmersiveWindow()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AvoqadoTheme.spacing.lg),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl))
        }
    }
}

/// Ancho máximo de la columna de contenido. Espejo exacto de iOS
/// (`MoreMenuView.maxContentWidth = 600`): en tablet horizontal el menú se lee
/// como una columna centrada, no como filas de 2000px con el chevron perdido.
private val MoreMenuContentMaxWidth = 600.dp

/// Tarjeta de identidad: con qué cuenta se inició sesión y con qué rol.
///
/// Comparte chrome exacto con [HeaderCard] (misma tarjeta, mismo chip, mismos
/// rótulos) para que se lea como parte del mismo sistema y no como un parche.
/// Se diferencia en dos cosas deliberadas: NO es tocable —hoy no hay pantalla de
/// cuenta a la que llevar, y una tarjeta que no responde al tacto enseña que no
/// hay nada detrás— y el rol viaja en una píldora propia, porque es el dato que
/// se viene a buscar y no puede quedar recortado detrás de un nombre largo.
///
/// 🔴 Nunca esconde un dato que falta: si no hay correo lo DICE. El modo de falla
/// que originó esta tarjeta fue justamente una app que callaba, y una identidad
/// a medias que se ve completa es peor que un hueco declarado.
@Composable
private fun IdentityCard(
    name: String?,
    email: String?,
    roleLabel: String?,
    dense: Boolean,
    onSwitchUser: () -> Unit = {},
    onLogout: () -> Unit = {},
) {
    val padding = if (dense) AvoqadoTheme.spacing.md else AvoqadoTheme.spacing.lg
    // Mismo tamaño de chip que HeaderCard, vía tokens: las tres tarjetas del
    // encabezado tienen que alinear su columna de texto al pixel.
    val chipSize = if (dense) AvoqadoTheme.dimensions.buttonSmall else AvoqadoTheme.dimensions.touchTarget
    val initials = initialsFor(name, email)

    // El nombre manda; si no hay nombre, el correo sube a primario para no
    // repetirlo abajo. El correo faltante se declara, no se omite.
    val primary = name ?: email ?: "Cuenta sin nombre"
    val secondary = when {
        name != null -> email ?: "Correo no disponible"
        email != null -> null // ya está arriba
        else -> "Correo no disponible"
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .padding(padding),
        ) {
            val identidad: @Composable (Modifier) -> Unit = { rowModifier ->
                Row(modifier = rowModifier, verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(chipSize)
                            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (initials != null) {
                            Text(
                                text = initials,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        } else {
                            Icon(
                                Icons.Outlined.Person,
                                contentDescription = null,
                                modifier = Modifier.size(AvoqadoTheme.dimensions.iconLarge),
                                tint = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = if (dense) AvoqadoTheme.spacing.sm else AvoqadoTheme.spacing.md),
                    ) {
                        Text(
                            text = "Sesión iniciada",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // El nombre cede espacio y se recorta; la píldora del rol
                            // nunca — es el dato que se vino a buscar.
                            Text(
                                text = primary,
                                style = if (dense) {
                                    MaterialTheme.typography.titleSmall
                                } else {
                                    MaterialTheme.typography.titleMedium
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
                            RolePill(roleLabel = roleLabel)
                        }
                        if (secondary != null) {
                            Text(
                                text = secondary,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            // Las dos acciones de "¿quién opera este aparato?" viven AQUÍ, junto a la identidad
            // que cambian, y no al final de una lista de treinta ajustes por la que hay que
            // hacer scroll (decisión del founder, 2026-08-29). «Cambiar usuario» va en color
            // porque es la de todos los días; «Cerrar sesión» queda al lado, sin peso visual,
            // porque es la excepcional — y no desaparece: el founder pidió conservar las dos.
            val acciones: @Composable () -> Unit = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                ) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(MaterialTheme.colorScheme.primary)
                            .clickable(onClick = onSwitchUser)
                            .padding(
                                horizontal = AvoqadoTheme.spacing.md,
                                vertical = AvoqadoTheme.spacing.sm,
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Cambiar usuario",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimary,
                            maxLines = 1,
                        )
                    }

                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .clickable(onClick = onLogout)
                            .padding(
                                horizontal = AvoqadoTheme.spacing.md,
                                vertical = AvoqadoTheme.spacing.sm,
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Cerrar sesión",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                        )
                    }
                }
            }

            // En celular (< 600 dp) los botones no caben junto al nombre, que se quedaba sin espacio:
            // ahí bajan a su propia fila. Espejo de `identityCard` en iOS (ancho compacto).
            if (maxWidth < 600.dp) {
                Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md)) {
                    identidad(Modifier.fillMaxWidth())
                    acciones()
                }
            } else {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    identidad(Modifier.weight(1f))
                    acciones()
                }
            }
        }
    }
}

/// El rol, en una píldora. Sin rol guardado lo dice con todas sus letras: el
/// server manda en permisos, y adivinar aquí un rol que la app no tiene sería
/// mentir sobre lo que la persona puede hacer.
@Composable
private fun RolePill(roleLabel: String?) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(horizontal = AvoqadoTheme.spacing.sm, vertical = AvoqadoTheme.spacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = roleLabel ?: "Rol no disponible",
            // El dueño le pone hasta 50 letras al puesto: con más de las que caben, «…» y el nombre de la persona se sigue viendo.
            modifier = Modifier.widthIn(max = 160.dp),
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = if (roleLabel != null) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 1,
        )
    }
}

/// Iniciales para el chip: del nombre si lo hay, si no la primera letra del
/// correo. Null → quien llama pinta el ícono genérico.
internal fun initialsFor(name: String?, email: String?): String? {
    val fromName = name.orEmpty()
        .split(' ')
        .filter { it.isNotBlank() }
        .take(2)
        .mapNotNull { it.firstOrNull() }
        .joinToString("") { it.uppercaseChar().toString() }
    if (fromName.isNotBlank()) return fromName

    val fromEmail = email.orEmpty().trim().firstOrNull { it.isLetterOrDigit() }
    return fromEmail?.uppercaseChar()?.toString()
}

/// Tarjeta de encabezado (Sucursal / Modo): chip de ícono + rótulo + valor +
/// acción a la derecha. Las dos comparten forma a propósito — antes el modo era
/// texto suelto y no se leía como algo tocable.
/** D3: el recuadro «Vales» en el renglón de la tablet chica, con la misma piel que «Modo». */
@Composable
private fun TarjetaValesCompacta(
    modifier: Modifier,
    value: String,
    hint: String?,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Card(
        modifier = modifier.clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Outlined.ConfirmationNumber,
                    contentDescription = null,
                    modifier = Modifier.size(AvoqadoTheme.dimensions.iconMedium),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = AvoqadoTheme.spacing.sm),
            ) {
                Text(
                    text = "Vales",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = value,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
                if (hint != null) {
                    Text(
                        text = hint,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun HeaderCard(
    icon: ImageVector,
    label: String,
    value: String,
    hint: String?,
    dense: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    trailing: @Composable () -> Unit,
) {
    val padding = if (dense) AvoqadoTheme.spacing.md else AvoqadoTheme.spacing.lg
    val chipSize = if (dense) 36.dp else 44.dp

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, onClick = onClick)
                .padding(padding),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(chipSize)
                    .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    icon,
                    contentDescription = null,
                    modifier = Modifier.size(AvoqadoTheme.dimensions.iconLarge),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = if (dense) AvoqadoTheme.spacing.sm else AvoqadoTheme.spacing.md),
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = value,
                    style = if (dense) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium,
                )
                if (hint != null) {
                    Text(
                        text = hint,
                        style = if (dense) MaterialTheme.typography.labelSmall else MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            trailing()
        }
    }
}

/** Un renglón del grupo de cierre de «Más» que sólo pone el POS de Windows; se pinta igual que los demás. */
data class RenglonDeEscritorio(val icono: ImageVector, val titulo: String, val valor: String?, val alTocar: () -> Unit)

/**
 * Los renglones que el POS de Windows agrega al final de «Más» (hz:a5fa2439:D2), y lo que abren. Los provee la raíz del
 * escritorio; en ANDROID nadie los provee (null) y «Más» se pinta como siempre.
 */
val LocalRenglonesDeEscritorio = staticCompositionLocalOf<(@Composable () -> List<RenglonDeEscritorio>)?> { null }

/// Una entrada del menú. Se modela como dato para poder filtrar por rol/plan
/// ANTES de pintar: el grupo conoce su membresía final y por tanto sabe cuál es
/// su última fila (sin divisor) y si quedó vacío (no se pinta).
private data class MenuEntry(
    val icon: ImageVector,
    val label: String,
    val onClick: () -> Unit,
    val subtitle: String? = null,
    val tierBadgeLabel: String? = null,
    /** El tier de [tierBadgeLabel]: decide el color aunque el plan tenga otro nombre. */
    val tierBadgeTier: PlanTier? = null,
    /** Apagada se VE y se explica en el subtítulo: nunca desaparece en silencio. */
    val enabled: Boolean = true,
    /** Número de pendientes junto al título (0 = sin insignia). Ej.: «Pedidos en línea» por aceptar. */
    val badgeCount: Int = 0,
)

@Composable
private fun MenuSection(
    title: String?,
    entries: List<MenuEntry>,
    dense: Boolean,
) {
    // Un grupo sin filas no deja encabezado colgado ni tarjeta hueca.
    if (entries.isEmpty()) return

    // `title = null` es el grupo de cierre (Ajustes y Atención al cliente): son destinos que
    // no pertenecen a ningún trabajo del piso, así que no merecen un encabezado propio.
    if (title != null) SectionHeader(title = title, dense = dense)
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            entries.forEachIndexed { index, entry ->
                MenuRow(
                    entry = entry,
                    dense = dense,
                    showDivider = index != entries.lastIndex,
                )
            }
        }
    }
    Spacer(modifier = Modifier.height(if (dense) AvoqadoTheme.spacing.md else AvoqadoTheme.spacing.lg))
}

@Composable
private fun SectionHeader(
    title: String,
    dense: Boolean,
) {
    Text(
        text = title,
        style = if (dense) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.padding(
            start = AvoqadoTheme.spacing.xxs,
            bottom = if (dense) AvoqadoTheme.spacing.xs else AvoqadoTheme.spacing.sm,
        ),
    )
}

@Composable
private fun MenuRow(
    entry: MenuEntry,
    dense: Boolean,
    showDivider: Boolean,
) {
    val verticalPadding = if (dense) AvoqadoTheme.spacing.sm else AvoqadoTheme.spacing.md
    val horizontalPadding = if (dense) AvoqadoTheme.spacing.md else AvoqadoTheme.spacing.lg
    val rowTextStyle = if (dense) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge
    val iconSize = if (dense) AvoqadoTheme.dimensions.iconMedium else AvoqadoTheme.dimensions.iconLarge
    val chevronSize = if (dense) AvoqadoTheme.dimensions.iconSmall else AvoqadoTheme.dimensions.iconMedium
    val gap = if (dense) AvoqadoTheme.spacing.sm else AvoqadoTheme.spacing.md
    // Sangría del divisor = padding + ancho fijo del ícono + hueco, para que
    // arranque bajo el texto y no de borde a borde (look de hoja de cálculo).
    val dividerInset = horizontalPadding + AvoqadoTheme.dimensions.iconLarge + gap

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = entry.enabled, onClick = entry.onClick)
            .alpha(if (entry.enabled) 1f else 0.5f)
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Ancho fijo (no el tamaño del glifo) para que todas las etiquetas
        // arranquen en la misma columna, tengan el ícono que tengan.
        Box(
            modifier = Modifier.width(AvoqadoTheme.dimensions.iconLarge),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                entry.icon,
                contentDescription = null,
                modifier = Modifier.size(iconSize),
                // Jerarquía: el ícono acompaña al texto (espejo de iOS `.primary`),
                // el chevron se apaga. Antes los tres eran el mismo gris.
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = gap),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = entry.label,
                    style = rowTextStyle,
                )
                if (entry.tierBadgeLabel != null) {
                    Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
                    TierBadge(tierLabel = entry.tierBadgeLabel, tier = entry.tierBadgeTier)
                }
                if (entry.badgeCount > 0) {
                    Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
                    androidx.compose.material3.Badge { Text(if (entry.badgeCount > 99) "99+" else "${entry.badgeCount}") }
                }
            }
            if (entry.subtitle != null) {
                Text(
                    text = entry.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Icon(
            Icons.Outlined.ChevronRight,
            contentDescription = null,
            modifier = Modifier.size(chevronSize),
            tint = MaterialTheme.colorScheme.outlineVariant,
        )
    }
    if (showDivider) {
        HorizontalDivider(modifier = Modifier.padding(start = dividerInset))
    }
}
