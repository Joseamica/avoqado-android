package com.avoqado.pos.tables.presentation

import androidx.compose.ui.draw.alpha
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.pos.domain.VigenciaDelDescuento
import com.avoqado.pos.pos.domain.paraOfrecer
import com.avoqado.pos.pos.domain.vigencia
import com.avoqado.pos.pos.presentation.cart.NINGUN_DESCUENTO_AHORA
import com.avoqado.pos.pos.presentation.cart.rememberAhoraDelNegocio
import com.avoqado.pos.tables.domain.horaDeApertura
import com.avoqado.pos.core.domain.printing.notaParaCocina
import com.avoqado.pos.pos.domain.enUnRenglon
import com.avoqado.pos.pos.domain.etiquetaEnCocina
import com.avoqado.pos.pos.domain.juntarExtrasRepetidos
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Print
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.tables.domain.FloorLayoutBuilder
import com.avoqado.pos.tables.domain.FloorTab
import com.avoqado.pos.tables.domain.etiquetaDeMesa
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.avoqado.pos.designsystem.components.AtajoDeTeclado
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.AvoqadoPillTextField
import com.avoqado.pos.designsystem.components.AvoqadoErrorToast
import com.avoqado.pos.designsystem.components.AvoqadoSuccessToast
import com.avoqado.pos.designsystem.components.PANEL_DE_BOTONES_APILADOS
import com.avoqado.pos.designsystem.components.PANEL_DE_DOS_MITADES
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoAdaptiveSizeClass
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.pos.data.model.avisoDeCategoriaDesactivada
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.parecidoACodigo
import com.avoqado.pos.pos.data.model.coincidenciasDeLaLectura
import com.avoqado.pos.pos.presentation.cart.AutomaticoEnElDetalle
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import com.avoqado.pos.pos.presentation.cart.LineaDeRebaja
import com.avoqado.pos.pos.presentation.cart.LineaDelAutomatico
import com.avoqado.pos.pos.presentation.product.ProductDetailPanel
import com.avoqado.pos.pos.presentation.product.ProductGridView
import com.avoqado.pos.pos.presentation.product.productoDeLaFicha
import com.avoqado.pos.pos.presentation.search.SearchOverlayView
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.clientaLigada
import com.avoqado.pos.tables.data.nombreParaElCobro
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarHost
import com.avoqado.pos.core.util.aCentavos
import com.avoqado.pos.core.util.findActivity
import com.avoqado.pos.designsystem.components.hayCapaEncima
import com.avoqado.pos.designsystem.components.panelEncima

/**
 * TABLE_SERVICE (PRO) — the DEDICATED table screen (Square's check view).
 * Isolated from the quick-sale register: left = the shared product grid,
 * right = the two-card check panel (sent per course with fire times + local
 * pending course slots). "Pagar" hands off to the register's proven PAYING
 * seam; everything ordering-related lives here.
 */
/** El toque real pasa por la guarda de la cuenta antes de abrir el flujo de pago. */
internal suspend fun prepararPagoDeMesa(viewModel: TableOrderViewModel, onReady: () -> Unit) {
    if (viewModel.preparePagar()) onReady()
}

/**
 * «Cobrar». Permisos 4e-5 (hz:1c2e2347:D7): en la mesa de otro mesero, sin `tables:pay-any`, primero pone su PIN un gerente y el cobro
 * sigue en [SigueElCobro]. Un PIN por cuenta: mientras siga en la mesa, los demás «Cobrar» entran directo.
 */
internal fun cobrarLaMesa(viewModel: TableOrderViewModel, abrirElCobro: () -> Unit) {
    if (viewModel.readOnlyForPayment.value && !viewModel.cobroAjenoAutorizado()) viewModel.autorizarCobroAjeno() else abrirElCobro()
}

/** Entre el toque en «Cobrar» y el cobro abierto: el PIN del gerente que ya regresó y el aviso de lo que falta liberar. */
@Composable
internal fun SigueElCobro(viewModel: TableOrderViewModel, abrirElCobro: () -> Unit, partesIguales: () -> Unit) {
    val cobro = viewModel.cobroDeLaMesa
    val alcance = rememberCoroutineScope()
    LaunchedEffect(cobro.abrirConElPin) { if (viewModel.usarCobroAutorizado()) abrirElCobro() }
    // Irse de la mesa, también por la barra de abajo, olvida el PIN: al volver se pide otro. Girar no es irse.
    val actividad = LocalContext.current.findActivity()
    DisposableEffect(viewModel) { onDispose { if (actividad?.isChangingConfigurations != true) viewModel.olvidarCobroAutorizado() } }
    cobro.avisoSinLiberar?.let { aviso ->
        fun seguir(decidido: AvisoSinLiberar?) {
            if (decidido == null) return
            // Con la ventana abierta pudo cambiar la persona: se vuelve a revisar si esta mesa se puede cobrar, también en «Partes iguales»
            // (si pide PIN, al volver se abre el cobro normal, y desde ahí se divide).
            cobrarLaMesa(viewModel, if (decidido.paraDividir) partesIguales else abrirElCobro)
        }
        AvisoSinLiberarDialog(aviso,
            onCerrar = { cobro.avisoSinLiberar = null },
            onLiberarYCobrar = { alcance.launch { seguir(viewModel.liberarYCobrar()) } },
            onCobrarSinLiberar = { seguir(viewModel.cobrarSinLiberar()) },
        )
    }
}

internal fun continuarPagoMixtoDeMesa(
    viewModel: TableOrderViewModel,
    apertura: String?,
    completion: com.avoqado.pos.payment.presentation.PaymentCompletion,
) {
    val cobro = viewModel.cobroDeLaMesa
    val sesion = viewModel.tableSession
    val contexto = sesion.contextoActual()
    val orderId = completion.orderId ?: return
    val paso = siguientePasoTrasCobrar(completion) as? PasoTrasCobrar.SiguienteParte ?: return
    fun sigueVigente() = apertura != null && cobro.abierto && cobro.apertura == apertura &&
        cobro.ultimoPago == completion && sesion.contextoActual() == contexto && sesion.current()?.orderId == orderId
    if (!sigueVigente()) return

    // D61: la autorización de la nueva apertura sigue en curso aunque se rehaga la composición.
    viewModel.viewModelScope.launch {
        if (!sigueVigente()) return@launch
        val listo = viewModel.preparePagar(saldoConfirmadoCents = paso.saldoCents)
        if (!sigueVigente()) return@launch
        if (!listo) {
            viewModel.cerrarCobroDeMesa()
            return@launch
        }
        cobro.semillaCents = paso.saldoCents
        cobro.ultimoPago = null
        cobro.abrir(continuacion = true)
    }
}

/**
 * D39 (ensayo 11 y 12-nov): «Ver productos» del cobro de una mesa decía «(1)» con 3 productos: el cobro lleva UN renglón «Cuenta
 * Mesa N» por el importe. Esto es SÓLO para la pantalla (`CartState.renglonesParaVer`, como los pedidos en línea); el ticket sigue en
 * «Cuenta Mesa N» (D4 de mesas40, 15-oct). Los renglones de la cuenta leída (los mismos de la pre-cuenta) y los de sus rondas en cola,
 * sólo si suman al centavo el subtotal del cobro: con un abono, un cargo por servicio o una cuenta que cambió, vacío y queda el renglón
 * de la cuenta. La lista nunca dice algo distinto de lo que se cobra. [combos]: los de la cuenta, con su nombre. PURA.
 */
internal fun renglonesDeLaMesaParaVer(cuenta: List<OrderDetailItem>, enCola: List<com.avoqado.pos.pos.data.model.CartItem>,
    subtotalCents: Int, combos: List<com.avoqado.pos.payment.data.model.OrderPromotionData> = emptyList()):
    List<com.avoqado.pos.payment.data.model.PaymentItem> {
    val renglones = renglonesDePreCuenta(cuenta).zip(combosDeLosRenglones(cuenta, combos)) { it, combo ->
        com.avoqado.pos.payment.data.model.PaymentItem(it.name, it.quantity, it.unitPrice, it.totalPrice, it.modifiers.orEmpty(), it.note, it.isCortesia,
            it.weightSummary, combo)
    } + enCola.map {
        com.avoqado.pos.payment.data.model.PaymentItem(it.name, it.quantity, it.effectiveUnitPrice + it.selectedModifiers.sumOf { m -> m.priceInCents },
            it.grossPrice, it.selectedModifiers.map { m -> m.modifierName }, it.itemNote, it.isCortesia, it.weightSummary,
            it.promotionInstanceId?.let { id -> com.avoqado.pos.printing.data.model.ComboPrintLines.Tag(id, it.promotionName ?: "Combo") })
    }
    return if (renglones.isNotEmpty() && renglones.sumOf { it.lineTotal } == subtotalCents) renglones else emptyList()
}

/**
 * hz:b0c28cec:D14: lo que imprime el ticket de una cuenta abierta SIN red en esta caja: sus rondas en cola, que son la cuenta entera (el
 * SERVIDOR todavía no la conoce y ninguna otra caja pudo cambiarla), sólo si suman al centavo lo que se cobra sin sus cobros por servicio,
 * que salen en su propio renglón (hz:28d26371:D2). [viva] es la sesión al abrir el cobro: ahí se escribió ese importe, no en la foto que
 * guarda la pantalla. Una cuenta del SERVIDOR queda vacía: su ticket sigue en «Cuenta Mesa N» sin red (D4 de mesas40). Van los `CartItem` y no los renglones
 * de pantalla para que el ticket agrupe combos y modificadores como en cualquier venta. PURA.
 */
internal fun renglonesDelPapelSinRed(viva: com.avoqado.pos.tables.data.TableSession.Active?,
    enCola: List<com.avoqado.pos.pos.data.model.CartItem>, subtotalCents: Int): List<com.avoqado.pos.pos.data.model.CartItem> =
    if (viva?.isProvisional == true && enCola.isNotEmpty() && enCola.sumOf { it.grossPrice } == subtotalCents - viva.serviceChargeCents) enCola
    else emptyList()

/** Lo rebajado que enseña el cobro de una mesa: [cents] como línea aparte (0 = un solo importe) y sus [nombres] para el papel. */
internal data class RebajaDeLaMesa(val cents: Int, val nombres: List<com.avoqado.pos.printing.receiptlayout.ReceiptDiscount>) {
    /** El de la línea única del cobro, que lee el CLIENTE: con varios distintos, el del primero mentiría por los demás. */
    val nombre: String get() = if (nombres.size > 1) com.avoqado.pos.customerdisplay.VARIOS_DESCUENTOS else nombres.firstOrNull()?.name ?: "Descuento"
}

/**
 * hz:3d4be3d8:D3: los descuentos de la cuenta y los automáticos de sus rondas por subir. Éstos sólo cuentan si se cobra la cuenta ENTERA: los
 * productos suman lo cobrado más lo rebajado. Con un abono, una ronda rechazada o una que el SERVIDOR ya tiene no suman, y queda lo de la
 * cuenta, que se enseña aparte sólo si cabe en lo que se va a cobrar. PURA.
 */
internal fun rebajaDeLaMesa(viva: com.avoqado.pos.tables.data.TableSession.Active?, cuenta: OrderDetail?,
    enCola: List<com.avoqado.pos.pos.data.model.CartItem>, cobrableCents: Int): RebajaDeLaMesa {
    val deLaCuenta = cuenta?.discountAmount?.aCentavos() ?: 0
    val conLaCola = deLaCuenta + enCola.sumOf { it.itemDiscountCents }
    val entera = renglonesDeLaMesaParaVer(cuenta?.items.orEmpty(), enCola, cobrableCents + conLaCola - (viva?.serviceChargeCents ?: 0)).isNotEmpty()
    val nombres = cuenta?.discounts.orEmpty().map { it.nombreParaElCliente to it.amount.aCentavos() } +
        if (entera) enCola.map { (it.nombreDelDescuento ?: "Descuento") to it.itemDiscountCents } else emptyList()
    return RebajaDeLaMesa(if (entera) conLaCola else deLaCuenta.takeIf { it < cobrableCents } ?: 0,
        com.avoqado.pos.printing.data.model.juntarPorNombre(nombres))
}

/**
 * hz:01dc5c72:D1: si un disparo de la pistola entra a la cuenta de la mesa. Con el cobro preparándose o abierto, no (el importe ya se
 * está congelando), ni por debajo de una ventana o un panel que tape la cuenta: el mesero no vería qué agregó. «Escanear» no es
 * ventana ni excepción: con el reloj checador encima de él tampoco entra (Codex r1 #1). PURA.
 */
internal fun disparoEntraALaCuenta(cobroAbierto: Boolean, panelEncima: Boolean, ventanasAbiertas: Int): Boolean =
    !cobroAbierto && !panelEncima && ventanasAbiertas == 0

/**
 * Cuántas de las ventanas contadas no frenan el disparo, como en Cobrar: la ficha de opciones (en tableta cuenta una; en teléfono, la
 * hoja y su contenido) y el aviso que se quita solo («marcaba 0», «enviado»), que no deja nada por decidir. Con su nota abierta la ficha
 * cuenta una más y sí frena. PURA.
 */
internal fun ventanasQueNoFrenan(fichaAbierta: Boolean, isTablet: Boolean, avisoPasajero: Boolean): Int =
    (if (!fichaAbierta) 0 else if (isTablet) 1 else 2) + (if (avisoPasajero) 1 else 0)

@Composable
fun TableOrderScreen(
    isTablet: Boolean,
    onExit: () -> Unit,
    onPagar: () -> Unit,
    onRevisarCobro: () -> Unit,
    viewModel: TableOrderViewModel = hiltViewModel(),
    catalogViewModel: CartViewModel = hiltViewModel(),
    promotionsViewModel: com.avoqado.pos.pos.presentation.promotions.PromotionsPanelViewModel = hiltViewModel(),
) {
    // SNAPSHOT, not collected: this screen OWNS the session — clearing it on
    // send/exit must not recompose into the null-guard (that double-fired
    // onExit and popped the NavHost empty → blank screen).
    // Snapshot MUTABLE: colectar la sesión causaba double-pop, pero el selector
    // de cuenta necesita reemplazarlo al cambiar de cheque.
    val pagarScope = rememberCoroutineScope()
    var preparandoPago by remember { mutableStateOf(false) }
    var session by remember { mutableStateOf(viewModel.tableSession.current()) }
    val check by viewModel.check.collectAsState()
    val chequeAlDia by viewModel.chequeAlDia.collectAsState()
    val preCuentaBlockedReason = chequeAlDia.let { viewModel.printPreBillBlockedReason }
    val splittableItems by viewModel.splittableItems.collectAsState()
    val isConnected by viewModel.isConnected.collectAsState()
    val blockedNotice by viewModel.blockedNotice.collectAsState()
    val revisarCobro = onRevisarCobro.takeIf { blockedNotice == MESA_COBRO_POR_REVISAR }
    val rechazados by viewModel.outboxRechazados.collectAsState()
    LaunchedEffect(rechazados) { viewModel.ponerAlDiaElAvisoDeLaCola() }
    val isLoadingCheck by viewModel.isLoadingCheck.collectAsState()
    val cuentaCompletaAqui = chequeAlDia.let { viewModel.cuentaCompletaAqui }
    // Un cambio propio en curso (asignar, comensales…) baja `chequeAlDia` un momento: es «actualizando», no «no se puede leer».
    // `cargaPedida`: el primer cuadro se pinta antes de que `loadCheck` arranque; sin esto saldría la línea de «sin leer».
    var cargaPedida by remember { mutableStateOf(false) }
    val cargandoCuenta = !cargaPedida || isLoadingCheck || chequeAlDia.let { viewModel.hayMutacionEnVuelo }
    val cuentaSinLeer = !cuentaCompletaAqui && !cargandoCuenta
    val pendingLines by viewModel.pending.collectAsState()
    val queuedLines by viewModel.queued.collectAsState()
    val rondasRechazadas by viewModel.rondasRechazadas.collectAsState()
    val selectedCourse by viewModel.selectedCourse.collectAsState()
    val availableCourses by viewModel.availableCourses.collectAsState()
    val courseNotice by viewModel.courseNotice.collectAsState()
    val promotionCatalog by promotionsViewModel.promociones.collectAsState()
    val promotionState by promotionsViewModel.estado.collectAsState()
    var showCombos by remember { mutableStateOf(false) }
    var selectedCombo by remember { mutableStateOf<com.avoqado.pos.pos.data.model.Promotion?>(null) }
    LaunchedEffect(session?.orderId) { viewModel.refreshServiceCourses(); promotionsViewModel.refresh() }
    LaunchedEffect(Unit) { viewModel.loadServiceCharges(enFondo = true) }
    // Extras de cada pieza de un combo: sólo con un SERVIDOR que los entiende (si no, null = se vende como hoy).
    val gruposDeLaPieza: (com.avoqado.pos.pos.data.model.PromotionOption) -> List<com.avoqado.pos.pos.data.model.ProductModifierGroup>? = { opcion ->
        com.avoqado.pos.pos.presentation.promotions.gruposDeLaPieza(opcion, catalogViewModel.products.value, promotionCatalog.componentModifiers)
    }
    selectedCombo?.let { combo ->
        com.avoqado.pos.pos.presentation.promotions.PromotionSheet(
            promocion = combo, onDismiss = { selectedCombo = null }, onConfirm = { _, _ -> }, courses = availableCourses,
            gruposDeLaPieza = gruposDeLaPieza,
            initialCourse = availableCourses.firstOrNull { it.legacyCourse == selectedCourse },
            onConfirmWithCourses = { selections, times, extras ->
                val marcadas = com.avoqado.pos.pos.presentation.promotions.piezasConExtras(combo, selections, gruposDeLaPieza)
                // Cancelada mientras se elegía: se cierra para que se lea el aviso, que queda detrás.
                if (viewModel.addPromotion(combo, selections, times, extras, marcadas) || motivoDeCuentaCancelada(check) != null) selectedCombo = null
            },
        )
    }
    val hideSent by viewModel.hideSent.collectAsState()
    val isSending by viewModel.isSending.collectAsState()
    val actionMessage by viewModel.actionMessage.collectAsState()
    val numeroDelMensaje by viewModel.numeroDelMensaje.collectAsState()
    val avisoDePrecio by viewModel.avisoDePrecio.collectAsState()
    val loyalty by viewModel.loyalty.collectAsState()
    val loyaltyFallo by viewModel.loyaltyFallo.collectAsState()
    // El canje es sólo en línea: hace falta red Y que el servidor conteste (WiFi sin internet deja `isConnected` en true). Es lo
    // mismo que prende la franja de «Sin conexión» de la app (`AppState.showOfflineBanner`).
    val servidorAlcanzable by viewModel.isServerReachable.collectAsState()
    val recompensasEnLinea = isConnected && servidorAlcanzable
    // D59 (D3, 12-nov): con la mesa abierta sin red, la cobraron en la terminal (TPV › Mesas); al volver la red esta pantalla
    // seguía ofreciendo «Pagar $65». Al volver red y servidor se relee la cuenta: sale «Ya pagado». Sólo en ese cambio, no al abrir.
    var estabaEnLinea by remember { mutableStateOf(recompensasEnLinea) }
    LaunchedEffect(recompensasEnLinea) {
        if (recompensasEnLinea && !estabaEnLinea) viewModel.loadCheck()
        estabaEnLinea = recompensasEnLinea
    }
    // «Recompensas»: prendido sólo si no hay motivo para apagarlo (sin red, sin cliente…); el motivo es el texto del botón gris.
    val motivoRecompensas = com.avoqado.pos.tables.data.motivoSinRecompensas(
        // Sin la cuenta al día del servidor no se sabe qué clienta tiene: ni «Agrega el cliente» ni el saldo de una clienta que otra
        // caja pudo quitar (Codex android r3 #2, r5 #1). Tocar el botón gris relee cuenta → saldo (`onRewardsBlocked`).
        tieneCliente = if (!cuentaCompletaAqui) null else check?.let { !it.customerId.isNullOrBlank() },
        lealtad = loyalty,
        fallo = loyaltyFallo,
        enLinea = recompensasEnLinea,
        // Mientras se relee la cuenta (una mutación propia, un acuse, el toque) el detalle que se ve es viejo (Codex android r7 #4).
        actualizandoCuenta = !cuentaCompletaAqui && cargandoCuenta,
        cuentaCancelada = motivoDeCuentaCancelada(check) != null,
        cuentaCambioAlLeer = loyalty?.let { l -> check?.let { com.avoqado.pos.tables.data.maximoCeroContradiceLaCuenta(l, it) } } == true,
    )
    val recompensasSinRed =
        !recompensasEnLinea || (loyalty == null && loyaltyFallo == com.avoqado.pos.core.data.network.FalloDeLectura.SIN_RED)
    // El aviso que dejó un toque al botón gris se queda en pantalla: si el motivo cambia, dice el nuevo. El VM sabe que el aviso es
    // de Recompensas, así que también se renueva al recrear la pantalla (Codex android r5 #2, r6 #5).
    LaunchedEffect(motivoRecompensas) { viewModel.renovarAvisoDeRecompensas(motivoRecompensas) }
    val serviceChargeOptions by viewModel.serviceCharges.collectAsState()
    val menus by viewModel.menus.collectAsState()
    val selectedMenuId by viewModel.selectedMenuId.collectAsState()
    val verTodo by viewModel.verTodo.collectAsState()
    // «Menú del aparato»: los ajustes vigentes en cada pintada, así un refresco repinta la mesa abierta.
    val filtroDelAparato: com.avoqado.pos.pos.presentation.product.FiltroDelAparatoViewModel = hiltViewModel()
    val visiblesDelAparato by filtroDelAparato.visibleCategoryIds.collectAsState()
    val menusDelAparatoIds by filtroDelAparato.visibleMenuIds.collectAsState()
    val productosDelCatalogo by catalogViewModel.enVenta.collectAsState()
    val categoriasConProductos = remember(productosDelCatalogo) {
        productosDelCatalogo.mapNotNullTo(HashSet()) { it.categoryId ?: it.category?.id }
    }
    val menuCategoryIds = com.avoqado.pos.pos.presentation.product.MenuDelAparato.filtroDeMesas(
        selectedMenuId, menus, menusDelAparatoIds, visiblesDelAparato, verTodo, categoriasConProductos,
    )
    // «Todo ▸» sólo cuando el filtro viene del aparato y no de un menú elegido.
    val verTodoDeLaCuadricula: (() -> Unit)? =
        if (com.avoqado.pos.pos.presentation.product.MenuDelAparato.muestraVerTodoEnMesas(
                selectedMenuId, menus, menusDelAparatoIds, visiblesDelAparato, verTodo, categoriasConProductos,
            )) ({ viewModel.verTodoElCatalogo() }) else null
    // El filtro del aparato cambió (refresco de 5 min) con la lista de menús ya cargada o uno elegido: se vuelve a pedir.
    // También cuando un refresco termina bien sin cambiar el filtro (`generacion`): pudieron cambiar las categorías de SU menú.
    val generacionDelFiltro by filtroDelAparato.generacion.collectAsState()
    LaunchedEffect(visiblesDelAparato, menusDelAparatoIds, generacionDelFiltro) {
        if (com.avoqado.pos.pos.presentation.product.MenuDelAparato.debeRecargarMenus(menus.isNotEmpty(), selectedMenuId != null)) {
            viewModel.loadMenus(menusDelAparatoIds, enFondo = true)
        }
    }
    val floorTables by viewModel.floorTables.collectAsState()
    // Propiedad de mesa: cheque de otro mesero + switch del venue encendido y
    // sin 'tables:manage-all' → pantalla read-only (el server refuerza con 403).
    val readOnlyCheck by viewModel.readOnlyCheck.collectAsState()
    val readOnlyForPayment by viewModel.readOnlyForPayment.collectAsState()
    val lockOwnerName by viewModel.lockOwnerName.collectAsState()
    // hz:52819893:D7: el cambio que el cobro dejó sin «Listo» en esta cuenta.
    val cambiosPorEntregar by viewModel.cambiosPorEntregar.collectAsState()
    val avisoDelCambio: @Composable () -> Unit = { AvisoDelCambioDeLaCuenta(cambiosPorEntregar) { viewModel.entregarCambios(it) } }

    val context = LocalContext.current
    var selectedProduct by remember { mutableStateOf<Product?>(null) }
    val porPesar by viewModel.porPesar.collectAsState()
    var notaDeLinea by remember { mutableStateOf<String?>(null) }
    val vendeComida = remember { viewModel.vendeComida }
    var showSearch by remember { mutableStateOf(false) }
    // Square's right-panel tabs: Cuenta (the check) / Acciones (the catalog).
    var panelTab by remember { mutableStateOf(PanelTab.CUENTA) }
    var showCustomAmount by remember { mutableStateOf(false) }
    var showPreparation by remember { mutableStateOf(false) }
    var showUrgentPreparation by remember { mutableStateOf(false) }
    var showMoveDialog by remember { mutableStateOf(false) }
    var showAssignSheet by remember { mutableStateOf(false) }
    var showWholeCortesia by remember { mutableStateOf<List<String>?>(null) } // abierta: los renglones que se veían al abrirla
    var showNameNotesDialog by remember { mutableStateOf(false) }
    var showCoversDialog by remember { mutableStateOf(false) }
    var showCustomerPicker by remember { mutableStateOf(false) }
    var showFulfillmentDialog by remember { mutableStateOf(false) }
    var showDiscountsDialog by remember { mutableStateOf(false) }
    var showSplitCheckDialog by remember { mutableStateOf(false) }
    var showSortCartDialog by remember { mutableStateOf(false) }
    var showCalculator by remember { mutableStateOf(false) }
    var showTimeClock by remember { mutableStateOf(false) }
    var showBarcodeScanner by remember { mutableStateOf(false) }
    // El diálogo de Recompensas vive en el VM: un 409 del candado de la oferta lo reabre con la oferta nueva.
    val recompensasAbiertas by viewModel.recompensasAbiertas.collectAsState()
    val avisoDelCanje by viewModel.avisoDelCanje.collectAsState()
    // Cada vez que vuelve la red (el WiFi, o sólo el servidor) se relee la cuenta y después el saldo: el saldo pudo gastarse y la
    // clienta cambiar en otra caja. Mientras llega, «Leyendo…», también en el diálogo abierto (Codex android r2 #2 y #3, r5 #1).
    LaunchedEffect(Unit) {
        kotlinx.coroutines.flow.combine(viewModel.isConnected, viewModel.isServerReachable) { red, servidor -> red && servidor }
            .distinctUntilChanged().drop(1).collect { enLinea -> if (enLinea) viewModel.releerRecompensas() }
    }
    var showCheckSwitcher by remember { mutableStateOf(false) }
    var pendingSwitchTarget by remember { mutableStateOf<com.avoqado.pos.tables.data.OpenCheckSummary?>(null) }
    var showServiceCharges by remember { mutableStateOf(false) }
    var showMenus by remember { mutableStateOf(false) }
    var showSplitModes by remember { mutableStateOf(false) }
    var showMerge by remember { mutableStateOf(false) }
    // Pago dedicado (Square): el flujo de pago se presenta AQUÍ, sin brincar al
    // register de retail. Mismo PaymentFlowViewModel, solo cambia el cascarón.
    //
    // 🔴 D61 (13-nov): TODO el estado del cobro de la mesa vive en el ViewModel de la mesa ([CobroDeLaMesa]), no en un
    // `remember`. Girar el aparato, cambiar el tema o el tamaño de letra recrea la Activity: la pantalla de cobro DESAPARECÍA
    // mientras su `PaymentFlowViewModel` seguía cobrando, y «Pagar» abría OTRO cobro de la misma mesa. `rememberSaveable` no
    // basta: en la N86 girar cambia el árbol de teléfono por el de tableta (Codex r1 #1). Al volver, la pantalla de cobro
    // recibe la MISMA apertura (`cobroDeLaMesa.apertura`) y sigue el mismo cobro. Se abre sólo con `cobroDeLaMesa.abrir()`.
    val cobroDeLaMesa = viewModel.cobroDeLaMesa
    var showPayment by cobroDeLaMesa::abierto
    var paymentSeedCents by cobroDeLaMesa::semillaCents
    var pendingSplitConfig by cobroDeLaMesa::reparto
    var ultimoPago by cobroDeLaMesa::ultimoPago
    var showSplitImporte by cobroDeLaMesa::dividiendo
    // I-1 (re-revisión): el «SÍ pasó» de la orden de esta mesa se pinta aquí y se reconoce; antes el flujo se cerraba callado.
    // D61: también sobrevive al giro: si se perdía, nadie lo reconocía.
    var previousChargeNotice by cobroDeLaMesa::avisoCobroAnterior
    val tablesViewModel: TablesViewModel = androidx.hilt.navigation.compose.hiltViewModel()
    var unknownBarcode by remember { mutableStateOf<String?>(null) }
    var codigoDoble by remember { mutableStateOf<String?>(null) }
    // Menú … por tiempo (¡Listo!/Repetir). Par (curso, abierto).
    var courseMenuTarget by remember { mutableStateOf<Pair<String?, String>?>(null) }
    var showDiscardDialog by remember { mutableStateOf(false) }
    var showAnularDialog by remember { mutableStateOf(false) }
    var compTarget by remember { mutableStateOf<OrderDetailItem?>(null) }
    var showPhoneCheck by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (!cobroDeLaMesa.abierto) viewModel.loadCheck()
        cargaPedida = true
    }
    // hz:39c8d06e:D1: con la pantalla al frente, se entera sola de lo que otra caja le cambió a la cuenta (un descuento desde la TPV).
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        viewModel.vigilarCambiosDeOtrosAparatos()
        onPauseOrDispose { viewModel.dejarDeVigilarOtrosAparatos() }
    }
    // TODOS los avisos de esta pantalla pasan por aquí: por qué no se puede mover
    // una cuenta, que un producto está agotado, que la cuenta no tiene cargos.
    //
    // Iban en Toast, que es la peor opción posible en este equipo. El Toast lo
    // dibuja el sistema fuera de la app: no respeta el tema, se lo puede comer
    // otra ventana, y en una Sunmi con pantalla de cliente no hay garantía de en
    // cuál de las dos aparece. Ya pasó con "Imprimir corte", cuyo Toast de "no
    // disponible" nadie vio nunca.
    //
    // Un Snackbar vive DENTRO de la app: sale siempre donde está el mesero, se ve
    // igual en claro y oscuro, y —esto importa para no volver a discutirlo— sí
    // aparece en el árbol de accesibilidad, así que se puede verificar que salió.
    val isReprinting by viewModel.isReprinting.collectAsState()
    val deshaciendo by viewModel.deshaciendo.collectAsState()
    val actionIsError by viewModel.actionIsError.collectAsState()
    val mensajeSinRed by viewModel.mensajeSinRed.collectAsState()
    val actionHint by viewModel.actionHint.collectAsState()
    // El aviso lo pinta el DESIGN SYSTEM (AvoqadoSuccessToast / AvoqadoErrorToast):
    // centrado, con el color que corresponde y con subtítulo para decir qué hacer.
    //
    // 🔴 Antes era un `SnackbarHost` crudo de Material anclado abajo: salía gris
    // —igual un éxito que un rechazo—, descentrado, y encima TAPABA el botón
    // "Pagar". Un fallo tiene que verse como fallo.
    //
    // El consumo ocurre en el `onDismiss` del toast, nunca antes de mostrarlo:
    // limpiar el estado primero cancelaba el aviso antes de que se pintara.

    // No session (e.g. process restore) — nothing to work on, back to the floor.
    var exited by remember { mutableStateOf(false) }
    fun exitOnce() {
        if (!exited) {
            exited = true
            onExit()
        }
    }
    if (session == null) {
        LaunchedEffect(Unit) { exitOnce() }
        return
    }
    val active = session ?: return
    val floorTable = floorTables.firstOrNull { it.id == active.tableId }
    val activa by viewModel.tableSession.active.collectAsState()
    // Con la sesión VIVA: a una cuenta que nació sin red, su acuse le cambia el id mientras se está viendo.
    val idsDeLaCuenta = active.idsDeLaOrden + activa?.idsDeLaOrden.orEmpty()
    // La caja está por regresar sola a la otra cuenta, o ya regresó y la pantalla no se entera: «Pagar» no se toca (hz:f240839f:D18).
    val cambiaraDeCuenta by viewModel.cambiaraDeCuenta.collectAsState()
    val cambiandoDeCuenta = cambiaraDeCuenta || activa?.idsDeLaOrden?.none { it in active.idsDeLaOrden } == true
    val nombreDeLaCuenta = com.avoqado.pos.tables.domain.etiquetaDeCuenta(active.etiqueta, floorTable?.openOrders.orEmpty(), idsDeLaCuenta)

    fun requestExit() {
        // Con «Enviando…» no hay nada que descartar: lo que se ve ya se mandó, y salir espera a que termine (hz:2eb4740a:D14).
        if (pendingLines.isNotEmpty() && !isSending) showDiscardDialog = true
        else {
            if (viewModel.exitToFloor()) exitOnce()
        }
    }
    BackHandler { if (!showPayment) requestExit() }
    // En WINDOWS, Esc cierra «Buscar» como su flecha «←» y se queda en la mesa; con el cobro o algo encima, Esc es de eso (hz:f240839f:D8).
    // `cobrandoAlgo`: también el de otra cuenta («Falta $20 de $100»), que se abre solo encima y no es barrera (hz:f61f7158:D1).
    val cobrandoAlgo by com.avoqado.pos.payment.domain.PaymentOverlayState.isPaying.collectAsState()
    AtajoDeTeclado(Key.Escape, activo = showSearch && !showCombos && !showPayment && !cobrandoAlgo && !hayCapaEncima()) {
        catalogViewModel.updateSearchQuery("")
        showSearch = false
    }
    // B3 (visto 1): su cobro y su liberación subieron con la pantalla abierta (fuera del cobro): se dice y «atrás» regresa al plano.
    // En el teléfono el aviso vive en «Ver cuenta», y «Pagar» la cerró: se vuelve a abrir (hz:f240839f:D18).
    // hz:815d3a29:D2: igual si otro aparato la canceló o la juntó; ese aviso lo pone la lectura de la cuenta.
    val motivoCancelada = motivoDeCuentaCancelada(check)
    LaunchedEffect(activa == null, showPayment, motivoCancelada) {
        if (activa == null && !showPayment && !exited) { showPhoneCheck = true; viewModel.showBlockedReason(CUENTA_CERRADA) }
        if (activa != null && motivoCancelada != null && !showPayment && !exited) { showPhoneCheck = true; panelTab = PanelTab.CUENTA }
    }

    /** Read-only por propiedad de mesa: avisa y bloquea la acción de EDITAR. */
    fun blockIfReadOnly(): Boolean {
        if (!readOnlyCheck) return false
        viewModel.showError("Mesa de ${lockOwnerName ?: "otro mesero"} — solo lectura")
        return true
    }

    /** hz:815d3a29:D2: con la cuenta cancelada, el toque dice por qué no hace nada; en el teléfono ese aviso vive en «Ver cuenta» y se abre. */
    fun avisaCancelada(): Boolean {
        viewModel.showBlockedReason(motivoDeCuentaCancelada(check) ?: return false)
        showPhoneCheck = true
        panelTab = PanelTab.CUENTA // «Cliente» no enseña avisos
        return true
    }

    fun handleProductTap(product: Product, automatico: AutomaticoDelRenglon? = viewModel.automaticoDe(product)) {
        // Mientras el cobro se prepara o está abierto, lo leído (cámara o pistola) no entra: el importe ya se está congelando.
        if (preparandoPago || showPayment || showSplitImporte) return
        if (blockIfReadOnly()) return
        if (avisaCancelada()) return // antes de pedir extras o peso
        if (product.soldByWeight) return viewModel.pedirPeso(product) // el peso manda sobre los extras, como en Cobrar
        if (product.hasModifiers) selectedProduct = product else viewModel.addProduct(product, automatico)
    }

    fun fireSend() {
        if (blockIfReadOnly() || avisaCancelada()) return
        // Square: Enviar se queda en la mesa — el panel muestra la ronda recién
        // enviada como bloque nuevo; se sale con Regresar/Guardar.
        viewModel.sendRound()
    }

    fun prepararPago(dividir: Boolean = false, onReady: () -> Unit) {
        if (preparandoPago) return
        preparandoPago = true
        pagarScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { // desde este toque ya no se cambia de cuenta (hz:f240839f:D18)
            // hz:fa553db3:D1: con algo sin liberar, primero sale el aviso; lo que elija la cajera vuelve a pasar por aquí.
            try { if (!viewModel.avisarSinLiberar(dividir)) prepararPagoDeMesa(viewModel, onReady) }
            finally { preparandoPago = false }
        }
    }

    val pantallaViva = remember { java.util.concurrent.atomic.AtomicBoolean(true) }
    DisposableEffect(Unit) { onDispose { pantallaViva.set(false) } }

    /**
     * La ÚNICA salida del cobro de la mesa hacia la cuenta (cancelar, cerrar «Dividir importe», «Venta nueva» con resto o sin
     * cobro confirmado, cobro anterior resuelto). 🔴 La sesión NO puede quedarse en PAYING (auditoría; D61): el tab Cobrar la
     * detectaría y sembraría el register con esta mesa —una venta retail acabaría registrada contra la orden de la mesa—,
     * `requiereRevisarSaldo` se la saltaría y `PaymentFlowViewModel.mesaDelCobro` la tomaría.
     *
     * Sólo la pantalla VIVA cierra: un aviso tardío de la composición que se fue al girar (p. ej. la X de «Dividir importe» a
     * media animación, que avisa al cancelarse) regresaría la sesión a ORDERING debajo del cobro que la pantalla nueva
     * restauró, y ese cobro ya no pagaría la orden de la mesa.
     */
    fun cerrarCobro() {
        if (!pantallaViva.get()) return
        viewModel.cerrarCobroDeMesa()
    }

    fun abrirElCobro() {
        prepararPago {
            paymentSeedCents = viewModel.tableSession.current()?.totalCents ?: 0
            if (paymentSeedCents <= 0) paymentSeedCents = viewModel.payableTotalCents
            pendingSplitConfig = com.avoqado.pos.payment.presentation.SplitConfig()
            ultimoPago = null
            // Al abrirse el cobro la cámara se cierra: no queda leyendo debajo del importe congelado.
            showBarcodeScanner = false
            showPhoneCheck = false
            cobroDeLaMesa.abrir()
        }
        // El motivo lo pone `preparePagar()`, que es quien SABE por qué no se
        // puede: sin cargos o ya pagada. La mesa de otro mesero se decide
        // antes, en `cobrarLaMesa`. Antes se ponía aquí un texto fijo ("no
        // tiene cargos") que era falso en la mayoría de los casos. Sigue siendo un aviso PERSISTENTE y no un Toast: en la Sunmi
        // los Toast quedan detrás de la pantalla del cliente y el toque parecía
        // no hacer nada.
    }

    fun firePagar() { if (viewModel.esLaCuentaALaVista(session)) cobrarLaMesa(viewModel) { abrirElCobro() } }

    // «Dividir la cuenta» se abrió para la otra: se cierra, o «En partes iguales» cobraba ésta (hz:f240839f:D18).
    AlCambiarDeCuenta(viewModel) { session = it.sesion; showSplitModes = false; if (it.cobrar) firePagar() }
    val separarEnGris = motivoDeSepararEnGris(splittableItems.size, cuentaSinLeer, viewModel.motivoParaNoSeparar)

    fun firePartesIguales() {
        if (viewModel.puedeDividirEnPartes()) prepararPago(dividir = true) {
            paymentSeedCents = viewModel.tableSession.current()?.totalCents ?: 0
            if (paymentSeedCents <= 0) paymentSeedCents = viewModel.payableTotalCents
            showBarcodeScanner = false
            cobroDeLaMesa.propinaDelCobro = 0
            showSplitImporte = true
        }
    }

    SigueElCobro(viewModel, abrirElCobro = { abrirElCobro() }, partesIguales = { firePartesIguales() })

    val tipoDeLaCuenta = viewModel.tipoDeLaCuenta(check)
    val elegirTipo: () -> Unit = { if (!blockIfReadOnly() && viewModel.puedeCambiarElTipo()) showFulfillmentDialog = true }
    val cambiarNota: (String, String?) -> Unit = { id, nota -> if (!isSending && !blockIfReadOnly()) viewModel.updatePendingNote(id, nota) }
    val cambiarAutomatico: (String, Boolean) -> Unit = { id, quitar ->
        if (!blockIfReadOnly()) if (quitar) viewModel.quitarAutomatico(id) else viewModel.volverAPonerAutomatico(id)
    }
    Box(modifier = Modifier.fillMaxSize()) {
    if (!showPayment) Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        // Square: el header (regresar + mesa + comensales) vive en la COLUMNA
        // IZQUIERDA — el panel del cheque gana toda la altura en tablet.
        val contextBar: @Composable (onBack: () -> Unit) -> Unit = { onBack ->
            Column {
                TableContextBar(
                    label = nombreDeLaCuenta + active.areaName?.let { " · $it" }.orEmpty(),
                    covers = floorTable?.comensalesDe(idsDeLaCuenta),
                    // La hora de ESTA cuenta (la del servidor o, abierta sin red, la del aparato); si no está en la lista, como antes.
                    openedAt = floorTable?.openOrders?.firstOrNull { it.id in idsDeLaCuenta }
                        ?.let(::horaDeApertura) ?: floorTable?.currentOrder?.createdAt,
                    onBack = onBack,
                    // Multi-cheque: cuál de las cuentas de la mesa estamos viendo.
                    checkIndex = floorTable?.openOrders?.indexOfFirst { it.id in idsDeLaCuenta }?.takeIf { it >= 0 },
                    checkCount = floorTable?.openOrders?.size ?: 0,
                    onSwitchCheck = { showCheckSwitcher = true },
                    porSincronizar = viewModel.separacionPorSincronizar,
                    tipo = tipoDeLaCuenta,
                    onTipo = elegirTipo,
                )
                if (readOnlyCheck) {
                    ReadOnlyOwnershipBanner(ownerName = lockOwnerName, puedeCobrar = !readOnlyForPayment)
                }
            }
        }

        if (isTablet) {
            com.avoqado.pos.pos.presentation.FilaConElCarrito(modifier = Modifier.fillMaxSize()) {
                Box(modifier = Modifier.weight(0.5f).fillMaxHeight()) {
                    // hz:cc708532:D3 (12-nov): mientras se busca, el buscador ocupa TODO el panel izquierdo. Debajo de la barra de la mesa,
                    // las pestañas y el aviso de tiempos, el teclado en pantalla no dejaba espacio para los resultados (visto en la D3).
                    // El campo NO se vacía al elegir: la cajera agrega varios productos de la misma búsqueda. La cuenta (derecha) no cambia.
                    if (showSearch && !showCombos) {
                        SearchOverlayView(
                            viewModel = catalogViewModel,
                            automaticoDe = viewModel::automaticoDe, grupoId = viewModel.grupoDeLaCuenta,
                            onProductTap = { p, automatico -> handleProductTap(p, automatico); showSearch = false },
                            onDismiss = { showSearch = false },
                        )
                    } else Column(modifier = Modifier.fillMaxSize()) {
                        contextBar { requestExit() }
                        HorizontalDivider()
                        Row(modifier = Modifier.fillMaxWidth()) {
                            TextButton(onClick = { showCombos = false }) { Text("Productos") }
                            TextButton(onClick = { showCombos = true }) { Text("Combos y paquetes") }
                        }
                        courseNotice?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(AvoqadoTheme.spacing.md)) }
                        Box(modifier = Modifier.weight(1f)) {
                            if (showCombos) {
                                com.avoqado.pos.pos.presentation.promotions.PromotionsPanel(vigentes = promotionCatalog.active, proximas = promotionCatalog.upcoming,
                                    estado = promotionState, planPermitido = promotionsViewModel.planPermitido, planRequerido = promotionsViewModel.planRequerido, tierRequerido = promotionsViewModel.tierRequerido, puedeAplicar = promotionsViewModel.puedeAplicar && !readOnlyCheck,
                                    onPromotionTap = { if (!avisaCancelada()) selectedCombo = it }, onYaEmpezo = promotionsViewModel::refrescarDeFondo)
                            } else {
                                Column(modifier = Modifier.fillMaxSize()) {
                                    TableSearchBar(onSearchTap = { showSearch = true })
                                    ProductGridView(
                                        viewModel = catalogViewModel,
                                        automaticoDe = viewModel::automaticoDe, grupoId = viewModel.grupoDeLaCuenta,
                                        onProductTap = { p, automatico -> handleProductTap(p, automatico) },
                                        menuCategoryIds = menuCategoryIds,
                                        onVerTodo = verTodoDeLaCuadricula,
                                    )
                                }
                            }
                        }
                    }
                }
                Box(
                    modifier = Modifier.width(1.dp).fillMaxHeight()
                        .background(MaterialTheme.colorScheme.outlineVariant),
                )
                Box(modifier = Modifier.weight(0.5f).fillMaxHeight()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            // 🔴 Sin esto las pestañas nacen en y=0, DEBAJO de la
                            // barra de estado (31px en la D3): el 60% del botón
                            // "Acciones"/"Cliente" no recibía el toque y el
                            // mesero no tenía forma de saber por qué. Medido en
                            // hardware el 2026-07-28.
                            .windowInsetsPadding(WindowInsets.statusBars),
                    ) {
                        avisoDelCambio()
                        PanelTabsRow(selected = panelTab, onSelect = { if (it == PanelTab.CUENTA || !blockIfReadOnly()) panelTab = it })
                        when (panelTab) {
                            PanelTab.CUENTA -> TableCheckPanel(
                                check = check,
                                isLoadingCheck = isLoadingCheck,
                                pendingLines = pendingLines,
                                queuedLines = queuedLines,
                                rondasRechazadas = rondasRechazadas,
                                selectedCourse = selectedCourse,
                                availableCourses = availableCourses,
                                hideSent = hideSent,
                                isSending = isSending,
                                onToggleHideSent = { viewModel.toggleHideSent() },
                                onSelectCourse = { viewModel.selectCourse(it) },
                                onAddCourse = { viewModel.addExtraCourse() },
                                onUrgent = { if (!blockIfReadOnly()) showUrgentPreparation = true },
                                onRemovePending = { viewModel.removePending(it) },
                                onEditNote = { id -> if (!isSending && !blockIfReadOnly()) notaDeLinea = id },
                                tipo = tipoDeLaCuenta.takeIf { vendeComida }, // «Corte de cabello · Para llevar» sobra (hz:0dc01bdd:D5)
                                onNota = cambiarNota,
                                onCambiarAutomatico = cambiarAutomatico,
                                onCycleSeat = { id ->
                                    val maxSeats = (check?.covers ?: floorTable?.comensalesDe(idsDeLaCuenta) ?: 4).coerceAtLeast(1)
                                    viewModel.cyclePendingSeat(id, maxSeats)
                                },
                                onSentItemTap = { item -> if (!item.isCortesia && !blockIfReadOnly()) compTarget = item },
                                onCourseMenu = { c, label -> courseMenuTarget = c to label },
                                pendingCount = viewModel.pendingCount,
                                pendingTotalCents = viewModel.pendingTotalCents,
                                saldo = viewModel.saldoDeMesa,
                                saldoDeMesaConocido = viewModel.saldoDeMesaConocido,
                                cuentaCompletaAqui = cuentaCompletaAqui,
                                cargandoCuenta = cargandoCuenta,
                                motivoCobradaAqui = viewModel.motivoCobradaAqui,
                                cambiandoDeCuenta = cambiandoDeCuenta,
                                motivoSinCargos = viewModel.motivoParaNoPagarSinCargos(cargandoCuenta),
                                onEnviar = { fireSend() },
                                onPrintCuenta = { viewModel.printPreBill() },
                                // Sin leer la cuenta, el toque la vuelve a pedir: «cuando vuelva la conexión» tiene que ser cierto.
                                onBlocked = { viewModel.showBlockedReason(it); if (cuentaSinLeer) viewModel.loadCheck() },
                                printBlockedReason = preCuentaBlockedReason,
                                blockedNotice = blockedNotice,
                                onDismissNotice = { viewModel.dismissBlockedNotice() },
                                onReviewPayment = revisarCobro,
                                onPagar = { firePagar() },
                                onGuardar = { requestExit() },
                            )
                            PanelTab.ACCIONES -> TableActionsPanel(
                                hasPending = pendingLines.isNotEmpty(),
                                hasSent = !check?.items.isNullOrEmpty(),
                                // na13e014: sin red, la ronda que sigue en la cola también se puede volver a imprimir.
                                puedeReimprimir = !check?.items.isNullOrEmpty() || queuedLines.isNotEmpty(),
                                printBlockedReason = preCuentaBlockedReason,
                                // Separar SÍ funciona sin red: las líneas enviadas
                                // offline se referencian por su externalId. Sin esto
                                // el botón quedaba gris justo cuando más se necesita.
                                // Hacen falta 2: uno se va y otro se queda.
                                canSeparar = separarEnGris == null,
                                cuentaSinLeer = cuentaSinLeer,
                                separarBlockedReason = separarEnGris.orEmpty(),
                                onDeshacer = if (viewModel.separadaDe == null && !deshaciendo) null else { { viewModel.deshacerSeparacion() } },
                                deshaciendo = deshaciendo,
                                motivoParaNoDeshacer = viewModel.motivoParaNoDeshacer,
                                motivoParaNoCancelar = viewModel.motivoParaNoCancelar,
                                motivoParaNoFusionar = viewModel.motivoParaNoFusionar,
                                isOffline = !isConnected,
                                cambioPorEntregar = cambiosPorEntregar.isNotEmpty(),
                                onBlocked = { motivo -> viewModel.showBlockedReason(motivo); if (cuentaSinLeer) viewModel.loadCheck() },
                                blockedNotice = blockedNotice,
                                onDismissNotice = { viewModel.dismissBlockedNotice() },
                                onReviewPayment = revisarCobro,
                                onClearPending = { viewModel.clearPending(); panelTab = PanelTab.CUENTA },
                                onAnular = { showAnularDialog = true },
                                onPrintPreBill = { viewModel.printPreBill() },
                                onReprintComandas = { viewModel.reprintComandas() },
                                isReprinting = isReprinting,
                                onCustomAmount = { showCustomAmount = true },
                                onMover = {
                                    if (pendingLines.isNotEmpty()) {
                                        viewModel.showError(ENVIA_ANTES_DE_MOVER)
                                    } else {
                                        showMoveDialog = true
                                    }
                                },
                                onAsignar = {
                                    catalogViewModel.fetchStaff()
                                    showAssignSheet = true
                                },
                                onCompWhole = { showWholeCortesia = viewModel.renglonesALaVista() },
                                onDividir = {
                                    if (viewModel.cambiosPorEntregar.value.isNotEmpty()) {
                                        viewModel.showBlockedReason(PRIMERO_ENTREGA_EL_CAMBIO)
                                    } else if (pendingLines.isNotEmpty()) {
                                        viewModel.showError(ENVIA_ANTES_DE_DIVIDIR)
                                    } else {
                                        showSplitModes = true
                                    }
                                },
                                onNameNotes = { showNameNotesDialog = true },
                                onCovers = { showCoversDialog = true },
                                onTipoDePedido = elegirTipo,
                                tipoConocido = tipoDeLaCuenta != null,
                                onDescuentos = { showDiscountsDialog = true },
                                onSepararCuenta = { showSplitCheckDialog = true },
                                onOrdenarCarrito = { showSortCartDialog = true },
                                onCalculadora = { showCalculator = true },
                                onMarcarEntrada = { showTimeClock = true },
                                onCajaAbierta = { viewModel.openCashDrawer() },
                                hasCashDrawer = viewModel.hasCashDrawer,
                                onEscanear = { showBarcodeScanner = true },
                                onRecompensas = { viewModel.abrirRecompensas() },
                                onCobrosServicio = { viewModel.loadServiceCharges(); showServiceCharges = true },
                                onMenus = { viewModel.loadMenus(menusDelAparatoIds); showMenus = true },
                                onFusionar = { showMerge = true },
                                hasLoyalty = motivoRecompensas == null,
                                rewardsBlockedReason = motivoRecompensas,
                                rewardsBlockedByConnection = recompensasSinRed,
                                // El toque gris también relee cuenta → saldo; el aviso se renueva con el motivo fresco (Codex android r7 #1).
                                onRewardsBlocked = { viewModel.mostrarAvisoDeRecompensas(it); viewModel.releerRecompensas() },
                            )
                            PanelTab.CLIENTE -> TableClientePanel(
                                customerName = check?.clientaLigada(),
                                porSubir = viewModel.clientePorSubir,
                                onPickCustomer = { showCustomerPicker = true },
                                onDetachCustomer = { viewModel.updateDetails(customerId = "", customerGroupId = "") },
                            )
                        }
                    }
                }
            }
        } else if (showSearch && !showCombos) {
            // D26 (12-nov, hz:e5ee98bc:D26): en pantalla chica el buscador ocupa TODA la cuenta, como en «Cobrar». Metido debajo de la
            // barra de la mesa y las pestañas, y encima de «Ver cheque», con el teclado abierto y los avisos de arriba («Sin conexión»,
            // «operaciones por revisar») no cabían ni el campo ni los resultados: el mesero escribía a ciegas (visto en la N86).
            // Al elegir un producto el campo se vacía (abría con el texto viejo). En tableta NO: ahí la cajera agrega varios de una búsqueda.
            SearchOverlayView(
                viewModel = catalogViewModel,
                automaticoDe = viewModel::automaticoDe, grupoId = viewModel.grupoDeLaCuenta,
                onProductTap = { p, automatico -> handleProductTap(p, automatico); catalogViewModel.updateSearchQuery(""); showSearch = false },
                onDismiss = { showSearch = false },
                llevas = pendingLines.takeIf { it.isNotEmpty() }?.let { "Sin mandar (${viewModel.pendingCount})" },
            )
        } else {
            Column(modifier = Modifier.fillMaxSize()) {
                contextBar { requestExit() }
                avisoDelCambio()
                HorizontalDivider()
                PestanasDelMenuAngosto(enCombos = showCombos, onCombos = { showCombos = it }, onBuscar = { showSearch = true })
                if (showCombos) {
                    Box(modifier = Modifier.weight(1f)) {
                        com.avoqado.pos.pos.presentation.promotions.PromotionsPanel(vigentes = promotionCatalog.active, proximas = promotionCatalog.upcoming,
                            estado = promotionState, planPermitido = promotionsViewModel.planPermitido, planRequerido = promotionsViewModel.planRequerido, tierRequerido = promotionsViewModel.tierRequerido, puedeAplicar = promotionsViewModel.puedeAplicar && !readOnlyCheck,
                            onPromotionTap = { if (!avisaCancelada()) selectedCombo = it }, onYaEmpezo = promotionsViewModel::refrescarDeFondo)
                    }
                } else {
                    Box(modifier = Modifier.weight(1f)) {
                        ProductGridView(
                            viewModel = catalogViewModel,
                            automaticoDe = viewModel::automaticoDe, grupoId = viewModel.grupoDeLaCuenta,
                            onProductTap = { p, automatico -> handleProductTap(p, automatico) },
                            menuCategoryIds = menuCategoryIds,
                            onVerTodo = verTodoDeLaCuadricula,
                        )
                    }
                }
                if (!readOnlyCheck) TiemposDelMenuAngosto(availableCourses, selectedCourse, courseNotice, onElegir = { viewModel.selectCourse(it) })
                // Phone bottom bar → full-screen check
                // 19-oct: sin lo sin mandar marcaba $0.00. Se lee `pendingLines` (estado observado), no un getter del VM, para que
                // la barra se repinte al agregar un producto.
                val saldoBarra = viewModel.saldoDeMesa.conSinMandar(pendingLines.sumOf { it.item.totalPrice })
                val totalCents = saldoBarra.porPagarCents
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.inverseSurface)
                        .clickable { showPhoneCheck = true }
                        .padding(horizontal = AvoqadoTheme.spacing.xl, vertical = AvoqadoTheme.spacing.lg),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Ver cuenta",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.inverseOnSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = if (viewModel.saldoDeMesaConocido && saldoBarra.confirmado &&
                            !cuentaSinNadaALaVista(cuentaCompletaAqui, check?.items.orEmpty().size, cargandoCuenta)) centsDisplay(totalCents)
                            else "Saldo por confirmar",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.inverseOnSurface,
                    )
                }
            }
            if (showPhoneCheck) {
                // Aquí y no arriba: registrado al abrir la cuenta, le gana al «atrás» de la categoría que queda debajo (hz:94a235df:D5).
                BackHandler(enabled = !showPayment) { showPhoneCheck = false }
                // Sin detener el toque, uno en un hueco de la cuenta llegaba al menú de abajo: cambiaba el tiempo o agregaba un producto.
                Box(modifier = Modifier.fillMaxSize().panelEncima().background(MaterialTheme.colorScheme.surface).pointerInput(Unit) { detectTapGestures { } }) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        contextBar { showPhoneCheck = false }
                        HorizontalDivider()
                        avisoDelCambio()
                        PanelTabsRow(selected = panelTab, onSelect = { if (it == PanelTab.CUENTA || !blockIfReadOnly()) panelTab = it })
                        when (panelTab) {
                            PanelTab.CUENTA -> TableCheckPanel(
                                check = check,
                                isLoadingCheck = isLoadingCheck,
                                pendingLines = pendingLines,
                                queuedLines = queuedLines,
                                rondasRechazadas = rondasRechazadas,
                                selectedCourse = selectedCourse,
                                availableCourses = availableCourses,
                                hideSent = hideSent,
                                isSending = isSending,
                                onToggleHideSent = { viewModel.toggleHideSent() },
                                onSelectCourse = { viewModel.selectCourse(it) },
                                onAddCourse = { viewModel.addExtraCourse() },
                                onUrgent = { if (!blockIfReadOnly()) showUrgentPreparation = true },
                                onRemovePending = { viewModel.removePending(it) },
                                onEditNote = { id -> if (!isSending && !blockIfReadOnly()) notaDeLinea = id },
                                tipo = tipoDeLaCuenta.takeIf { vendeComida }, // «Corte de cabello · Para llevar» sobra (hz:0dc01bdd:D5)
                                onNota = cambiarNota,
                                onCambiarAutomatico = cambiarAutomatico,
                                onCycleSeat = { id ->
                                    val maxSeats = (check?.covers ?: floorTable?.comensalesDe(idsDeLaCuenta) ?: 4).coerceAtLeast(1)
                                    viewModel.cyclePendingSeat(id, maxSeats)
                                },
                                onSentItemTap = { item -> if (!item.isCortesia && !blockIfReadOnly()) compTarget = item },
                                onCourseMenu = { c, label -> courseMenuTarget = c to label },
                                pendingCount = viewModel.pendingCount,
                                pendingTotalCents = viewModel.pendingTotalCents,
                                saldo = viewModel.saldoDeMesa,
                                saldoDeMesaConocido = viewModel.saldoDeMesaConocido,
                                cuentaCompletaAqui = cuentaCompletaAqui,
                                cargandoCuenta = cargandoCuenta,
                                motivoCobradaAqui = viewModel.motivoCobradaAqui,
                                cambiandoDeCuenta = cambiandoDeCuenta,
                                motivoSinCargos = viewModel.motivoParaNoPagarSinCargos(cargandoCuenta),
                                onEnviar = { showPhoneCheck = false; fireSend() },
                                onPrintCuenta = { viewModel.printPreBill() },
                                // Sin leer la cuenta, el toque la vuelve a pedir: «cuando vuelva la conexión» tiene que ser cierto.
                                onBlocked = { viewModel.showBlockedReason(it); if (cuentaSinLeer) viewModel.loadCheck() },
                                printBlockedReason = preCuentaBlockedReason,
                                blockedNotice = blockedNotice,
                                onDismissNotice = { viewModel.dismissBlockedNotice() },
                                onReviewPayment = revisarCobro,
                                onPagar = { firePagar() },
                                onGuardar = { showPhoneCheck = false; requestExit() },
                            )
                            PanelTab.ACCIONES -> TableActionsPanel(
                                hasPending = pendingLines.isNotEmpty(),
                                hasSent = !check?.items.isNullOrEmpty(),
                                // na13e014: sin red, la ronda que sigue en la cola también se puede volver a imprimir.
                                puedeReimprimir = !check?.items.isNullOrEmpty() || queuedLines.isNotEmpty(),
                                printBlockedReason = preCuentaBlockedReason,
                                // Separar SÍ funciona sin red: las líneas enviadas
                                // offline se referencian por su externalId. Sin esto
                                // el botón quedaba gris justo cuando más se necesita.
                                // Hacen falta 2: uno se va y otro se queda.
                                canSeparar = separarEnGris == null,
                                cuentaSinLeer = cuentaSinLeer,
                                separarBlockedReason = separarEnGris.orEmpty(),
                                onDeshacer = if (viewModel.separadaDe == null && !deshaciendo) null else { { viewModel.deshacerSeparacion() } },
                                deshaciendo = deshaciendo,
                                motivoParaNoDeshacer = viewModel.motivoParaNoDeshacer,
                                motivoParaNoCancelar = viewModel.motivoParaNoCancelar,
                                motivoParaNoFusionar = viewModel.motivoParaNoFusionar,
                                isOffline = !isConnected,
                                cambioPorEntregar = cambiosPorEntregar.isNotEmpty(),
                                onBlocked = { motivo -> viewModel.showBlockedReason(motivo); if (cuentaSinLeer) viewModel.loadCheck() },
                                blockedNotice = blockedNotice,
                                onDismissNotice = { viewModel.dismissBlockedNotice() },
                                onReviewPayment = revisarCobro,
                                onClearPending = { viewModel.clearPending(); panelTab = PanelTab.CUENTA },
                                onAnular = { showAnularDialog = true },
                                onPrintPreBill = { viewModel.printPreBill() },
                                onReprintComandas = { viewModel.reprintComandas() },
                                isReprinting = isReprinting,
                                onCustomAmount = { showCustomAmount = true },
                                onMover = {
                                    if (pendingLines.isNotEmpty()) {
                                        viewModel.showError(ENVIA_ANTES_DE_MOVER)
                                    } else {
                                        showMoveDialog = true
                                    }
                                },
                                onAsignar = {
                                    catalogViewModel.fetchStaff()
                                    showAssignSheet = true
                                },
                                onCompWhole = { showWholeCortesia = viewModel.renglonesALaVista() },
                                onDividir = {
                                    if (viewModel.cambiosPorEntregar.value.isNotEmpty()) {
                                        viewModel.showBlockedReason(PRIMERO_ENTREGA_EL_CAMBIO)
                                    } else if (pendingLines.isNotEmpty()) {
                                        viewModel.showError(ENVIA_ANTES_DE_DIVIDIR)
                                    } else {
                                        showSplitModes = true
                                    }
                                },
                                onNameNotes = { showNameNotesDialog = true },
                                onCovers = { showCoversDialog = true },
                                onTipoDePedido = elegirTipo,
                                tipoConocido = tipoDeLaCuenta != null,
                                onDescuentos = { showDiscountsDialog = true },
                                onSepararCuenta = { showSplitCheckDialog = true },
                                onOrdenarCarrito = { showSortCartDialog = true },
                                onCalculadora = { showCalculator = true },
                                onMarcarEntrada = { showTimeClock = true },
                                onCajaAbierta = { viewModel.openCashDrawer() },
                                hasCashDrawer = viewModel.hasCashDrawer,
                                onEscanear = { showBarcodeScanner = true },
                                onRecompensas = { viewModel.abrirRecompensas() },
                                onCobrosServicio = { viewModel.loadServiceCharges(); showServiceCharges = true },
                                onMenus = { viewModel.loadMenus(menusDelAparatoIds); showMenus = true },
                                onFusionar = { showMerge = true },
                                hasLoyalty = motivoRecompensas == null,
                                rewardsBlockedReason = motivoRecompensas,
                                rewardsBlockedByConnection = recompensasSinRed,
                                // El toque gris también relee cuenta → saldo; el aviso se renueva con el motivo fresco (Codex android r7 #1).
                                onRewardsBlocked = { viewModel.mostrarAvisoDeRecompensas(it); viewModel.releerRecompensas() },
                            )
                            PanelTab.CLIENTE -> TableClientePanel(
                                customerName = check?.clientaLigada(),
                                porSubir = viewModel.clientePorSubir,
                                onPickCustomer = { showCustomerPicker = true },
                                onDetachCustomer = { viewModel.updateDetails(customerId = "", customerGroupId = "") },
                            )
                        }
                    }
                }
            }
        }
    }

        if (!showPayment) actionMessage?.let { mensaje ->
            val numero = numeroDelMensaje // hz:dcc82294:D6: dos avisos con el mismo texto son dos, cada uno con su tiempo
            if (actionIsError) {
                androidx.compose.runtime.key(numero, mensaje) {
                    AvoqadoErrorToast(
                        message = mensaje,
                        subtitle = actionHint,
                        onDismiss = { viewModel.consumeActionMessage(mensaje, numero) },
                        durationMs = TableOrderViewModel.duracionDelAvisoDeError(actionHint, mensaje),
                    )
                }
            } else if (mensaje == mensajeSinRed) {
                // D14: «Sin conexión… necesita internet» es un estado normal: gris con el wifi, y con tiempo para leerlo.
                androidx.compose.runtime.key(numero, mensaje) {
                    com.avoqado.pos.designsystem.components.AvoqadoWarningToast(
                        message = mensaje,
                        onDismiss = { viewModel.consumeActionMessage(mensaje, numero) },
                        durationMs = maxOf(4000L, tiempoDeLeer(mensaje)),
                        sinRed = true,
                        pasajero = TableOrderViewModel.dejaSeguirLaPistola(mensaje),
                    )
                }
            } else {
                // hz:d8f737a3:D3 (Codex r11 #3): cada aviso distinto monta el suyo con su propio reloj; sin esto, el de lo quitado
                // heredaba lo que le quedaba al de 1.6 s (o al revés) si llegaban dos seguidos.
                androidx.compose.runtime.key(mensaje) {
                    AvoqadoSuccessToast(
                        message = mensaje,
                        onDismiss = { viewModel.consumeActionMessage(mensaje, numero) },
                        durationMs = TableOrderViewModel.duracionDelAvisoDeExito(mensaje),
                        pasajero = TableOrderViewModel.dejaSeguirLaPistola(mensaje),
                    )
                }
            }
        }
        // El mismo aviso que en Cobrar. Aquí nadie está pagando y llega solo, a veces a media captura: se quita en 5 s y no le quita la
        // pistola a la cuenta. Espera a que se vaya el otro.
        if (!showPayment && actionMessage == null) avisoDePrecio?.let { aviso ->
            com.avoqado.pos.designsystem.components.AvoqadoWarningToast(
                message = com.avoqado.pos.pos.data.model.TITULO_AVISO_DE_PRECIO,
                subtitle = aviso,
                onDismiss = { viewModel.descartarAvisoDePrecio() },
                durationMs = 5_000L,
                pasajero = true,
            )
        }
    // hz:f9598584:D1: `active` es la foto de cuando se abrió la mesa; con su id local, al volver el internet la hoja salía vacía.
    val sesionViva by viewModel.tableSession.active.collectAsState()
    val cuentaAlDia = active.alDia(sesionViva)
    if (showPreparation) com.avoqado.pos.kds.presentation.PreparationServiceScreen(
        orderId = cuentaAlDia.orderId, folio = cuentaAlDia.orderNumber, letrero = { viewModel.letreroDeCocina(cuentaAlDia) }, onDismiss = { showPreparation = false })
    if (showUrgentPreparation) com.avoqado.pos.kds.presentation.PreparationServiceScreen(
        orderId = cuentaAlDia.orderId, folio = cuentaAlDia.orderNumber, letrero = { viewModel.letreroDeCocina(cuentaAlDia) }, onDismiss = { showUrgentPreparation = false }, urgentSelection = true)

    // Nota de una línea pendiente («sin aceite»): la misma hoja que el carrito de Mostrador.
    // Si la línea ya se envió mientras la hoja estaba abierta, simplemente no se pinta.
    notaDeLinea?.let { id -> pendingLines.firstOrNull { it.item.id == id } }?.let { linea ->
        val id = linea.item.id
        NotaDeLineaPendiente(
            isTablet = isTablet,
            nota = linea.item.itemNote.orEmpty(),
            onGuardar = { viewModel.updatePendingNote(id, it); notaDeLinea = null },
            onCerrar = { notaDeLinea = null },
            conNotasRapidas = vendeComida,
        )
    }

    // Product detail (modifiers/notes) — adds land on the SELECTED course.
    selectedProduct?.let { elegido ->
        val product = productoDeLaFicha(elegido)
        // El que enseña la ficha es el que entra (hz:3d4be3d8:D3).
        val automatico = remember(product.id, viewModel.grupoDeLaCuenta) { viewModel.automaticoDe(product) }
        ProductDetailPanel(
            product = product,
            isTablet = isTablet,
            automatico = automatico,
            onAddToCart = { quantity, modifiers, note, isCortesia, cortesiaReason, _, _, _ ->
                viewModel.addProductWithModifiers(
                    product, quantity, modifiers, note,
                    isCortesia = isCortesia, cortesiaReason = cortesiaReason, automatico = automatico,
                )
                selectedProduct = null
            },
            onDismiss = { selectedProduct = null },
            // La ficha del teléfono es otra ventana: sin esto, un disparo con ella abierta se perdía en silencio (como en Cobrar).
            teclasDeLaHoja = catalogViewModel::procesarTecla,
            // Encargo 1afe04: la cuenta de la mesa no guarda ajustes de precio (se tiraban en silencio): la fila no sale.
            ajusteDePrecio = com.avoqado.pos.pos.domain.AccesoAlAjuste.NO_APLICA,
            conNotasRapidas = vendeComida,
        )
    }

    // Venta por kilo (hz:a9657299:D1). Con el cobro preparándose o abierto espera: el importe ya se está congelando.
    porPesar.firstOrNull()?.takeIf { !preparandoPago && !showPayment && !showSplitImporte }?.let { pieza ->
        // Se crean sólo al pesar: la mesa que no vende por kilo no lee los ajustes de la báscula.
        val bascula: com.avoqado.pos.scale.ScaleCaptureViewModel = hiltViewModel()
        val ajustes: com.avoqado.pos.areatickets.presentation.AreaTicketOperationsViewModel = hiltViewModel()
        val estadoDeLaBascula by bascula.state.collectAsState()
        val ajustesDelAparato by ajustes.state.collectAsState()
        LaunchedEffect(pieza.captura.apertura, ajustesDelAparato.settings?.scaleIntegration) {
            bascula.start(ajustesDelAparato.settings?.scaleIntegration)
        }
        // Se para al cerrarse como sea: X, «Agregar», otra cuenta, otra persona o salir de la mesa.
        DisposableEffect(Unit) { onDispose { bascula.stop() } }
        // El que enseña esta ventana es el que entra (hz:3d4be3d8:D3).
        val automatico = remember(pieza.captura.apertura, viewModel.grupoDeLaCuenta) { viewModel.automaticoDe(pieza.captura.product) }
        VentanaDePeso(
            pieza = pieza,
            isTablet = isTablet,
            scaleState = estadoDeLaBascula,
            onRetryScale = bascula::retry,
            onAdd = { apertura, kg -> viewModel.agregarPesada(apertura, kg, automatico) },
            onDismiss = viewModel::cerrarPesada,
            automatico = automatico,
        )
    }

    if (showMoveDialog) {
        // Mover nunca ofrece fichas de barra (para eso está Unir).
        val freeTables = com.avoqado.pos.tables.domain.destinosDeMover(floorTables, origen = active.tableId)
            .sortedWith(FloorLayoutBuilder.ordenNatural()) // develop: orden natural (M2 antes que M10)
        MoveTableDialog(
            tables = freeTables,
            onDismiss = { showMoveDialog = false },
            onConfirm = { targetId ->
                showMoveDialog = false
                viewModel.moveTable(targetId) { ok, msg ->
                    viewModel.mostrarResultado(ok, msg)
                    if (ok) exitOnce()
                }
            },
        )
    }

    if (showAssignSheet) {
        val staffOptions by catalogViewModel.staffOptions.collectAsState()
        val isStaffLoading by catalogViewModel.isStaffLoading.collectAsState()
        val staffError by catalogViewModel.staffError.collectAsState()
        com.avoqado.pos.pos.presentation.cart.StaffSelectorSheet(
            staff = staffOptions,
            selectedStaffId = "",
            isLoading = isStaffLoading,
            error = staffError,
            onStaffSelected = { staff ->
                showAssignSheet = false
                viewModel.assignWaiter(staff.id, staff.fullName)
            },
            onDismiss = { showAssignSheet = false },
        )
    }


    courseMenuTarget?.let { (course, label) ->
        val count = (check?.items?.filter { it.course == course }?.sumOf { it.quantity } ?: 0) +
            viewModel.porSincronizarDelTiempo(course).sumOf { it.item.quantity }
        val perProduct = viewModel.seLiberaPorProducto(course)
        AvoqadoDialog(
            title = label,
            description = "${com.avoqado.pos.core.util.Plurales.articulos(count)} en este tiempo.",
            onDismiss = { courseMenuTarget = null },
            actionButton = {
                PrimaryButton(
                    text = if (perProduct) "Ver preparación y liberar" else "¡MARCHAR!",
                    onClick = {
                        courseMenuTarget = null
                        if (perProduct) showPreparation = true else viewModel.marcharCourse(course)
                    },
                    fullWidth = true,
                )
            },
        ) {
            if (perProduct && viewModel.hayPorMarchar(course)) TextButton(
                onClick = { courseMenuTarget = null; viewModel.marcharCourse(course) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("¡MARCHAR!") }
            // "Repetir" es la acción secundaria: queda sobre el botón primario,
            // no compitiendo a su lado como en el AlertDialog anterior.
            TextButton(
                onClick = {
                    courseMenuTarget = null
                    viewModel.repeatCourse(course)
                    panelTab = PanelTab.CUENTA
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Repetir") }
        }
    }

    // Lo leído por la cámara de «Escanear» y por la pistola entra por el MISMO camino: el código se busca contra el catálogo YA
    // cacheado (sku/gtin viajan en /products).
    val alEscanearLectura: (String, String?) -> Unit = { barcode, lecturaUs ->
        showBarcodeScanner = false
        fun buscar(codigo: String) = catalogViewModel.products.value.find { product ->
            product.sku == codigo || product.barcode == codigo || product.gtin == codigo
        } ?: catalogViewModel.products.value.parecidoACodigo(codigo)
        // D14 (rediseño tras Codex r6): primero la lectura del aparato, como antes; la de EE. UU. sólo para productos.
        // Las dos son las MISMAS teclas: si cada una es un producto distinto, no se adivina.
        val delAparato = buscar(barcode)
        val enIngles = lecturaUs?.let { catalogViewModel.products.value.coincidenciasDeLaLectura(it) }.orEmpty()
        // Codex r8 #2: si la del aparato empató entre productos, no se elige uno de la otra lectura (como en develop).
        val empateDelAparato = delAparato == null && lecturaUs != null &&
            catalogViewModel.products.value.coincidenciasDeLaLectura(barcode).isNotEmpty()
        val matched = delAparato ?: enIngles.singleOrNull()?.takeUnless { empateDelAparato }
        val doble = if (delAparato != null) enIngles.any { it.id != delAparato.id } else !empateDelAparato && enIngles.size > 1
        if (lecturaUs != null && doble) {
            codigoDoble = com.avoqado.pos.pos.presentation.cart.avisoDeCodigoDoble(barcode.trim(), lecturaUs.trim())
        } else if (matched?.categoriaEncendida == false) {
            viewModel.showError(avisoDeCategoriaDesactivada(matched))
        } else if (matched != null) {
            // Como en Cobrar: en el teléfono la ficha tapa la cuenta, y lo que entró sin opciones quedaría detrás.
            if (!isTablet && (matched.soldByWeight || !matched.hasModifiers)) selectedProduct = null
            handleProductTap(matched)
            panelTab = PanelTab.CUENTA
        } else {
            unknownBarcode = barcode
        }
    }
    // La pistola (USB/Bluetooth) y el lector integrado de Sunmi entregan por `LectorHidBus`, con «Escanear» abierto o cerrado
    // (hz:01dc5c72:D1), como en Cobrar. Sólo con esta pantalla RESUMED: al cambiar de pestaña la saliente y Cobrar conviven ~700 ms y
    // el código entraba a las dos (Codex d2 #1).
    val alDisparar by rememberUpdatedState<(com.avoqado.pos.pos.data.CodigoLeido) -> Unit> { leido ->
        if (disparoEntraALaCuenta(
                // `isPaying`: el cobro de otra cuenta encima de la mesa tampoco cuenta como ventana (hz:f61f7158:D1).
                cobroAbierto = preparandoPago || showPayment || showSplitImporte || com.avoqado.pos.payment.domain.PaymentOverlayState.isPaying.value,
                // Éstos tapan toda la pantalla sin ser ventana: `ventanasAbiertas` no los cuenta.
                panelEncima = showPreparation || showUrgentPreparation || showCustomerPicker || porPesar.isNotEmpty(),
                ventanasAbiertas = com.avoqado.pos.bloqueo.PantallaDelPos.ventanasAbiertas.value -
                    // El del precio espera a que se vaya el otro: nunca hay más de uno.
                    ventanasQueNoFrenan(fichaAbierta = selectedProduct != null, isTablet = isTablet,
                        avisoPasajero = actionMessage != null || avisoDePrecio != null),
            )
        ) alEscanearLectura(leido.texto, leido.lecturaUs)
    }
    val ciclo = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(ciclo) {
        ciclo.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            catalogViewModel.codigosEscaneados.collect { alDisparar(it) }
        }
    }

    // "Escanear" (Acciones): mismo escáner que la venta rápida.
    if (showBarcodeScanner) {
        BackHandler { showBarcodeScanner = false }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .pointerInput(Unit) { detectTapGestures { } }, // un toque en lo negro llegaba al producto o al botón de abajo
        ) {
            com.avoqado.pos.pos.presentation.scanner.BarcodeScannerView(
                // Si la pistola ya cerró el recuadro, lo que la cámara traía en camino no agrega (Codex d2 #3).
                // Con el cobro de otra cuenta encima no agrega, y se cierra: la cámara no vuelve a leer hasta abrirla otra vez (hz:f61f7158:D1).
                onBarcodeScanned = { codigo -> if (cobrandoAlgo) showBarcodeScanner = false else if (showBarcodeScanner) alEscanearLectura(codigo, null) },
                lectorIntegrado = remember { com.avoqado.pos.pos.data.LectorIntegradoSunmi.hay() },
                onDismiss = { showBarcodeScanner = false },
            )
        }
    }

    codigoDoble?.let { aviso ->
        AvoqadoDialog(
            title = "Dos productos con esta etiqueta",
            description = aviso,
            onDismiss = { codigoDoble = null },
            actionButton = { PrimaryButton(text = "Entendido", onClick = { codigoDoble = null }, fullWidth = true) },
        ) {}
    }

    unknownBarcode?.let { scannedCode ->
        AvoqadoDialog(
            title = "Producto no encontrado",
            description = "Ningún producto del catálogo tiene el código $scannedCode.",
            onDismiss = { unknownBarcode = null },
            actionButton = {
                PrimaryButton(
                    text = "Entendido",
                    onClick = { unknownBarcode = null },
                    fullWidth = true,
                )
            },
        ) {}
    }

    if (showCheckSwitcher) {
        val cuentas = floorTable?.openOrders ?: emptyList()
        AvoqadoDialog(
            title = "Cuentas de la mesa",
            onDismiss = { showCheckSwitcher = false },
        ) {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    cuentas.forEachIndexed { index, cuenta ->
                        val esActual = cuenta.id in idsDeLaCuenta
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !esActual) {
                                    showCheckSwitcher = false
                                    if (pendingLines.isNotEmpty()) {
                                        pendingSwitchTarget = cuenta
                                    } else {
                                        viewModel.switchToCheck(cuenta)?.let { session = it }
                                    }
                                }
                                .padding(vertical = AvoqadoTheme.spacing.sm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = cuenta.name?.takeIf { it.isNotBlank() } ?: "Cuenta ${index + 1}",
                                    fontWeight = if (esActual) FontWeight.Bold else FontWeight.Normal,
                                )
                                Text(
                                    text = com.avoqado.pos.core.util.Plurales.articulos(cuenta.itemCount) + (cuenta.waiterName?.let { " · $it" } ?: ""),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(textoCuentaEnPlano(cuenta), fontWeight = FontWeight.SemiBold)
                            if (esActual) {
                                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
                                Text("Actual", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
        }
    }

    // Del toque en «Pagar» a su último aviso todo es el cobro, también «Dividir importe». Una sola señal, sin hueco al pasar de uno a otro, o un
    // «Ver» en espera saltaría justo ahí (hz:d4b40380:D3).
    if (preparandoPago || showPayment || showSplitImporte || previousChargeNotice != null) DisposableEffect(Unit) {
        com.avoqado.pos.payment.domain.PaymentOverlayState.setPaying(true)
        onDispose { com.avoqado.pos.payment.domain.PaymentOverlayState.setPaying(false) }
    }

    if (showSplitImporte) {
        com.avoqado.pos.payment.presentation.SplitPaymentSheet(
            totalCents = paymentSeedCents,
            // hz:14c40593:D4 (H46): en Mesas hay un solo «Por producto»: separar la cuenta, que se cobra aparte.
            items = emptyList(),
            porProductoApagado = YA_TIENE_UN_COBRO.takeIf {
                cobroDeLaMesa.yaCobroUnaParte(viewModel.tableSession.current()?.idsDeLaOrden.orEmpty(), paymentSeedCents)
            } ?: separarEnGris,
            onPorProducto = {
                cerrarCobro()
                showSplitCheckDialog = true
            },
            // La sesión VIVA: `session` es la foto de cuando se abrió la pantalla, aún con el id local de una cuenta recién abierta.
            personasQueFaltan = cobroDeLaMesa.personasQueFaltan(viewModel.tableSession.current()?.idsDeLaOrden.orEmpty(), paymentSeedCents),
            propinaQueSeQuitaCents = remember { maxOf(viewModel.propinaSinCobrar(), cobroDeLaMesa.propinaDelCobro) },
            // D61: cerrar «Dividir importe» sin elegir es salir del cobro: la mesa regresa a ORDERING (antes se quedaba en PAYING).
            onDismiss = { cerrarCobro() },
            onConfirm = { config ->
                viewModel.olvidarPropinaAlDividir()
                showSplitImporte = false
                pendingSplitConfig = config
                ultimoPago = null
                cobroDeLaMesa.abrir()
            },
        )
    }

    if (showPayment) {
        val aperturaActiva = cobroDeLaMesa.apertura
        // 🔴 Semilla ESTABLE (auditoría): construir el CartState inline generaba
        // un id nuevo por recompose y PaymentFlowScreen (LaunchedEffect(cartState))
        // REINICIABA el flujo — hasta con un cargo en vuelo en la terminal.
        // 🔴 El desglose del cobro mostraba "Subtotal $107.10 / Total $107.10"
        // con un descuento de $11.90 aplicado: la línea se sembraba con el
        // total YA descontado, así que el descuento era INVISIBLE para el
        // cliente que lo pidió, y dos renglones idénticos no dicen nada.
        //
        // Se siembra el subtotal REAL y el descuento como línea aparte. El
        // total no cambia (subtotal - descuento = lo mismo que antes), así que
        // no toca lo que se cobra: sólo lo que se ve.
        val enCola = queuedLines.map { it.item }
        val rebaja = rebajaDeLaMesa(viewModel.tableSession.current(), check?.takeIf { it.id in idsDeLaCuenta }, enCola, paymentSeedCents)
        val paymentCart = carritoDelCobro(paymentSeedCents, session?.orderId, rebaja.cents, nombreDeLaCuenta) { nombre ->
            // Sólo se desglosa cuando el descuento CABE en lo que se va a
            // cobrar. En un pago parcial/split la semilla es menor que el
            // cheque completo y desglosarlo daría un total equivocado.
            val subtotal = paymentSeedCents + rebaja.cents
            com.avoqado.pos.pos.presentation.cart.CartState(
                items = listOf(
                    com.avoqado.pos.pos.data.model.CartItem(
                        type = com.avoqado.pos.pos.data.model.CartItemType.CustomAmount,
                        name = "Cuenta $nombre",
                        unitPrice = subtotal,
                    ),
                ),
                renglonesParaVer = renglonesDeLaMesaParaVer(check?.takeIf { it.id in idsDeLaCuenta }?.items.orEmpty(),
                    enCola, subtotal, check?.promotions.orEmpty()),
                renglonesDelPapel = renglonesDelPapelSinRed(viewModel.tableSession.current(), enCola, subtotal),
                descuentosDelPapel = rebaja.nombres,
                orderDiscount = if (rebaja.cents > 0) {
                    com.avoqado.pos.pos.data.model.Discount(
                        id = "order-discount",
                        // Este nombre también lo lee el CLIENTE en su pantalla: nunca la razón interna de un descuento viejo.
                        name = rebaja.nombre,
                        value = rebaja.cents / 100.0,
                        type = "FIXED",
                    )
                } else {
                    null
                },
            )
        }
        // El cobro ocupa el mismo destino y hereda la ventana inmersiva del POS.
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
            com.avoqado.pos.payment.presentation.PaymentFlowScreen(
                cartState = paymentCart,
                splitConfig = pendingSplitConfig,
                // D61: la apertura del ViewModel de la mesa: tras girar (también de teléfono a tableta) es la MISMA y el
                // flujo sigue el cobro en vuelo en vez de arrancar otro.
                apertura = aperturaActiva,
                cobroDesdeMesa = true,
                habilitarPagoMixtoDeMesa = pendingSplitConfig.type == com.avoqado.pos.payment.presentation.SplitType.FULL_PAYMENT,
                continuacionDePagoMixto = cobroDeLaMesa.continuacionDePagoMixto,
                onSiguienteParte = { continuarPagoMixtoDeMesa(viewModel, aperturaActiva, it) },
                // El cheque ya trae su cliente asignado; el recibo lo
                // muestra en vez de pedirlo otra vez al cerrar la mesa.
                preselectedCustomerId = check?.customerId,
                preselectedCustomerName = check?.nombreParaElCobro(),
                onSplitImporte = dividir@{ saldoConfirmadoCents, propinaCents ->
                    // D7 v22: false = no sale de aquí (la pantalla o la apertura ya no son ésta; su propia salida anula).
                    if (!pantallaViva.get() || !showPayment || cobroDeLaMesa.apertura != aperturaActiva) return@dividir false
                    saldoConfirmadoCents?.let { paymentSeedCents = it }
                    cobroDeLaMesa.propinaDelCobro = propinaCents
                    showPayment = false
                    showSplitImporte = true
                    true
                },
                onPaymentCommitted = alConfirmar@{ completion ->
                    if (completion.saldoConfirmado != null && cobroDeLaMesa.apertura != aperturaActiva ||
                        completion.esDeOtraCuenta(viewModel.tableSession.current()?.orderId)
                    ) return@alConfirmar
                    cobroDeLaMesa.anotarPago(completion)
                    when {
                        completion.liquidaLaMesa() ->
                            tablesViewModel.finishTableAfterPayment(cobroEnCola = completion.parteEnCola != null)
                        completion.saldoConfirmado == null && completion.remainingBalanceCents > 0 ->
                            viewModel.registrarAbonoLegacy(completion)
                    }
                },
                onDone = {
                    val pago = ultimoPago
                    if (siguientePasoTrasCobrar(pago) == PasoTrasCobrar.Salir && pago?.liquidaLaMesa() == true) {
                        ultimoPago = null
                        showPayment = false
                        pendingSplitConfig = com.avoqado.pos.payment.presentation.SplitConfig()
                        exitOnce()
                    } else {
                        cerrarCobro()
                    }
                },
                onCancel = { cerrarCobro() },
                onPreviousChargeResolved = { message ->
                    cerrarCobro()
                    previousChargeNotice = message
                },
            )
        }
    }
    }

    // Mismo diálogo que el checkout: dinero de un cobro que el cajero creía sin confirmar. Cerrarlo —con la X o con
    // «Entendido»— lo reconoce: nunca un lazo que exija volver a cerrarlo para poder cobrar la mesa.
    previousChargeNotice?.let { message ->
        // El MISMO ViewModel del cobro (mismo dueño de navegación); se pide aquí para no crearlo antes de cobrar.
        val paymentFlowViewModel: com.avoqado.pos.payment.presentation.PaymentFlowViewModel = hiltViewModel()
        AvoqadoDialog(
            title = "Cobro anterior",
            description = com.avoqado.pos.payment.domain.CancelacionDeCobro.avisoDeCobroAnterior(message),
            onDismiss = {
                previousChargeNotice = null
                paymentFlowViewModel.reconocerCobroAnteriorResuelto()
            },
            actionButton = {
                PrimaryButton(
                    text = "Entendido",
                    onClick = {
                        previousChargeNotice = null
                        paymentFlowViewModel.reconocerCobroAnteriorResuelto()
                    },
                    fullWidth = true,
                )
            },
        ) {}
    }

    pendingSwitchTarget?.let { target ->
        AvoqadoDialog(
            title = "Productos sin enviar",
            description = "Tienes productos sin enviar a cocina. Si cambias de cuenta ahora se descartan.",
            onDismiss = { pendingSwitchTarget = null },
            // Se descarta comanda: no se sale por un toque al vacío.
            dismissOnClickOutside = false,
            actionButton = {
                PrimaryButton(
                    text = "Descartar y cambiar",
                    onClick = {
                        pendingSwitchTarget = null
                        viewModel.switchToCheck(target)?.let { session = it }
                    },
                    fullWidth = true,
                    destructive = true,
                )
            },
        ) {}
    }

    // La lista sale del VM: reconoce ESTA cuenta por todos sus ids (lee disco), no sólo por el de la sesión.
    val otrasParaFusionar by produceState<List<Pair<com.avoqado.pos.tables.data.DiningTable, com.avoqado.pos.tables.data.OpenCheckSummary>>?>(
        null, showMerge, floorTables, session?.orderId) { value = if (showMerge) viewModel.cuentasParaFusionar() else null }
    val otras = otrasParaFusionar
    if (showMerge && otras != null) {
        MergeOrdersDialog(
            otras = otras,
            onDismiss = { showMerge = false },
            onPick = { sourceId, sourceTableId ->
                showMerge = false
                // Ola 8: lo encolado sale gris, no con la palomita. El SERVIDOR ya dice el motivo y qué hacer.
                viewModel.mergeFrom(sourceId, sourceTableId, onDone = viewModel::mostrarResultado)
                panelTab = PanelTab.CUENTA
            },
        )
    }

    if (showSplitModes) {
        // Un último toque en esta ventana, ya cerrada o con otra cuenta activa, no hace nada (hz:f240839f:D18).
        fun alElegir(hacer: () -> Unit) {
            val vale = showSplitModes && viewModel.esLaCuentaALaVista(session)
            showSplitModes = false
            if (vale) hacer()
        }
        SplitModesDialog(
            seatsWithItems = viewModel.seatsWithItems,
            motivoParaNoSeparar = separarEnGris,
            onDismiss = { showSplitModes = false },
            onPorPuesto = {
                alElegir {
                    viewModel.splitBySeat { ok, msg ->
                        viewModel.mostrarResultado(ok, msg)
                        if (ok) exitOnce()
                    }
                }
            },
            onPorArticulo = { alElegir { showSplitCheckDialog = true } },
            // con esta ventana abierta la mesa pudo pasar a otro mesero
            onPartesIguales = { alElegir { cobrarLaMesa(viewModel) { firePartesIguales() } } },
        )
    }

    if (showMenus) {
        MenusDialog(
            menus = com.avoqado.pos.pos.presentation.product.MenuDelAparato.menusDelAparato(menus, menusDelAparatoIds),
            selectedMenuId = selectedMenuId,
            todosEsActual = com.avoqado.pos.pos.presentation.product.MenuDelAparato.marcaTodosActual(selectedMenuId, menuCategoryIds),
            onDismiss = { showMenus = false },
            onPick = { id ->
                showMenus = false
                viewModel.selectMenu(id)
                panelTab = PanelTab.CUENTA
            },
        )
    }

    if (showServiceCharges) {
        val cargoEnCurso by viewModel.botonEnCurso.collectAsState()
        val cargosQuitados by viewModel.botonesQuitados.collectAsState()
        val cobrosLeidos by viewModel.cobrosLeidos.collectAsState()
        ServiceChargesDialog(
            enCurso = cargoEnCurso?.removeSuffix(":${active.alDia(activa).orderId}"), // el de otra cuenta que se relee no es «Aplicando…» aquí
            quitados = cargosQuitados,
            options = serviceChargeOptions,
            applied = check?.serviceCharges ?: emptyList(),
            porSincronizar = viewModel.cobrosPorSincronizar,
            leidos = cobrosLeidos,
            onDismiss = { showServiceCharges = false },
            onApply = { id -> viewModel.applyServiceCharge(id); panelTab = PanelTab.CUENTA },
            onRemove = { id -> viewModel.removeServiceCharge(id) },
            onQuitarPorSincronizar = { id -> viewModel.quitarCobroPorSincronizar(id) },
        )
    }

    if (recompensasAbiertas) {
        // El diálogo pinta sólo la lectura fresca que pidió el toque (cuenta y después saldo); mientras, el motivo («Leyendo…», «Sin
        // conexión…», «No se pudo leer…»), nunca datos viejos (Codex android r6 #1). Tras un 409, «La cuenta cambió».
        RewardsDialog(
            loyalty = loyalty,
            motivo = motivoRecompensas,
            aviso = avisoDelCanje,
            enLinea = recompensasEnLinea,
            aplicados = check?.discounts.orEmpty(),
            onDismiss = { viewModel.cerrarRecompensas() },
            onRedeem = { pts, monto ->
                viewModel.redeemPoints(pts, monto)
                panelTab = PanelTab.CUENTA
            },
        )
    }

    if (showSortCartDialog) {
        SortCartDialog(
            onDismiss = { showSortCartDialog = false },
            onPick = { mode ->
                showSortCartDialog = false
                viewModel.sortPending(mode)
                panelTab = PanelTab.CUENTA
            },
        )
    }

    if (showCalculator) {
        CalculatorDialog(onDismiss = { showCalculator = false })
    }

    if (showTimeClock) {
        com.avoqado.pos.timeclock.presentation.TimeClockSheet(
            repository = viewModel.timeEntryRepository,
            onDismiss = { showTimeClock = false },
        )
    }

    if (showSplitCheckDialog) SepararEnOtraCuenta(viewModel, splittableItems, sinRed = !recompensasEnLinea) { separada ->
        showSplitCheckDialog = false
        if (separada) panelTab = PanelTab.CUENTA
    }

    if (showFulfillmentDialog) VentanaDeTipo(tipoDeLaCuenta, onDismiss = { showFulfillmentDialog = false }) {
        showFulfillmentDialog = false
        viewModel.updateDetails(orderType = it)
    }

    // hz:9520ac8a:D2: la ventana de Descuentos (y sus motivos) vive en su propia función: `TableOrderScreen` se pasaba del tamaño
    // máximo de un método de la JVM al compilar WINDOWS («Method too large»).
    if (showDiscountsDialog) DescuentosDeLaCuenta(viewModel, catalogViewModel, check?.discounts ?: emptyList()) { showDiscountsDialog = false }

    showWholeCortesia?.let { vistos ->
        WholeCortesiaDialog(
            onDismiss = { showWholeCortesia = null },
            onConfirm = { reason ->
                showWholeCortesia = null
                viewModel.compWholeCheck(reason, vistos)
                panelTab = PanelTab.CUENTA
            },
        )
    }

    if (showNameNotesDialog) NombreYNotas(viewModel, check?.customerName.orEmpty()) { showNameNotesDialog = false }

    if (showCoversDialog) {
        CoversDialog(
            initial = check?.covers ?: floorTable?.comensalesDe(idsDeLaCuenta) ?: 2,
            onDismiss = { showCoversDialog = false },
            onConfirm = { covers ->
                showCoversDialog = false
                viewModel.updateDetails(covers = covers)
            },
        )
    }

    if (showCustomerPicker) {
        BackHandler { showCustomerPicker = false }
        AtajoDeTeclado(Key.Escape) { showCustomerPicker = false }
        val customersViewModel: com.avoqado.pos.customers.presentation.CustomersViewModel =
            androidx.hilt.navigation.compose.hiltViewModel()
        Box(
            modifier = Modifier
                .fillMaxSize()
                .panelEncima()
                .background(MaterialTheme.colorScheme.surface)
                .pointerInput(Unit) { detectTapGestures { } },
        ) {
            com.avoqado.pos.customers.presentation.CustomersView(
                viewModel = customersViewModel,
                onCustomerSelected = { customer ->
                    showCustomerPicker = false
                    viewModel.updateDetails(customerId = customer.id, customerGroupId = customer.customerGroup?.id.orEmpty())
                },
                onDismiss = { showCustomerPicker = false },
                onCreateCustomer = { },
                canCreateCustomer = false,
            )
        }
    }

    if (showCustomAmount) {
        CustomAmountDialog(
            onDismiss = { showCustomAmount = false },
            onConfirm = { name, cents ->
                showCustomAmount = false
                viewModel.addCustomAmount(name, cents)
                panelTab = PanelTab.CUENTA
            },
        )
    }

    if (showDiscardDialog) {
        AvoqadoDialog(
            title = "Productos sin enviar",
            description = "Tienes ${com.avoqado.pos.core.util.Plurales.articulos(viewModel.pendingCount)} sin enviar a cocina. Si sales ahora se descartan.",
            onDismiss = { showDiscardDialog = false },
            dismissOnClickOutside = false,
            actionButton = {
                PrimaryButton(
                    text = "Descartar y salir",
                    onClick = {
                        showDiscardDialog = false
                        if (viewModel.exitToFloor()) exitOnce()
                    },
                    fullWidth = true,
                    destructive = true,
                )
            },
        ) {}
    }

    compTarget?.let { target ->
        // Flautas (20-nov): lo enviado se anula o se regala, en la misma ventana.
        RenglonEnviadoDialog(
            productName = com.avoqado.pos.pos.data.model.nombreConPeso(target.productName ?: "Producto", target.weightQuantity),
            sinAnular = motivoParaNoAnular(target, check),
            onDismiss = { compTarget = null },
            extras = target.extras,
            onAnular = { reason ->
                compTarget = null
                viewModel.voidSentItem(target.id, reason)
            },
            onCortesia = { reason ->
                compTarget = null
                viewModel.compSentItem(target.id, reason)
            },
        )
    }

    if (showAnularDialog) {
        if ((check?.cobrosConSaldo ?: 0) > 0 && check?.paymentStatus != "PAID") {
            // Permisos 4e-2 (hz:1c2e2347:D7): el tope del PIN es lo que dice la cuenta leída; mientras se vuelve a leer («ya no sirve»
            // la autorización), «Regresar» no se toca.
            com.avoqado.pos.payment.presentation.DialogoDeRegresoDeSaldo(active.alDia(activa).orderId, check?.cobrosConSaldo ?: 0,
                check?.saldoConTarjetasCents, false, lecturaAlDia = chequeAlDia, onReleer = { viewModel.loadCheck() },
                onDismiss = { showAnularDialog = false }, onCancelada = {
                    showAnularDialog = false
                    viewModel.regresoDeSaldoConfirmado(active.alDia(activa).orderId)
                    exitOnce()
                })
        } else AnularCuentaDialog(
            etiqueta = nombreDeLaCuenta,
            onDismiss = { showAnularDialog = false },
            onConfirm = { reason ->
                showAnularDialog = false
                viewModel.anularCuenta(reason) { ok, msg ->
                    viewModel.mostrarResultado(ok, msg)
                    if (ok) exitOnce()
                }
            },
        )
    }
}

// MARK: - Context bar

@Composable
internal fun TableContextBar(
    label: String,
    covers: Int?,
    openedAt: String?,
    onBack: () -> Unit,
    checkIndex: Int? = null,
    checkCount: Int = 0,
    onSwitchCheck: () -> Unit = {},
    porSincronizar: Boolean = false,
    /** hz:0dc01bdd:D3: cómo se entrega; null = todavía no se sabe y no se dice nada. */
    tipo: String? = null,
    onTipo: (() -> Unit)? = null,
) {
    val nowMs by produceState(initialValue = System.currentTimeMillis()) {
        while (true) {
            kotlinx.coroutines.delay(30_000)
            value = System.currentTimeMillis()
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .clickable(onClick = onBack),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Volver", modifier = Modifier.size(20.dp))
        }
        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val parts = buildList {
                covers?.takeIf { it > 0 }?.let { add("$it persona${if (it == 1) "" else "s"}") }
                elapsedSince(openedAt, nowMs)?.let { add(it) }
                if (porSincronizar) add("Por sincronizar")
            }
            if (parts.isNotEmpty()) {
                Text(
                    text = parts.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs)) {
            if (tipo != null && onTipo != null) PastillaDeTipo(tipo, onTipo)
            // Solo aparece cuando la mesa TIENE varias cuentas: deja claro en cuál
            // estás y permite cambiar sin volver al plano.
            if (checkCount > 1 && checkIndex != null) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable(onClick = onSwitchCheck)
                        .padding(horizontal = AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Cuenta ${checkIndex + 1} de $checkCount",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Icon(
                        Icons.Default.ArrowDropDown,
                        contentDescription = "Cambiar de cuenta",
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

// MARK: - Check panel (the two Square cards)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TableCheckPanel(
    check: OrderDetail?,
    isLoadingCheck: Boolean,
    pendingLines: List<TableOrderViewModel.PendingLine>,
    /** Offline-first: rondas enviadas SIN red (impresas + en outbox), esperando sync. */
    queuedLines: List<TableOrderViewModel.PendingLine> = emptyList(),
    /** hz:61702e3d:D3: las rondas de [queuedLines] que el SERVIDOR rechazó (no van a sincronizar). */
    rondasRechazadas: Set<String> = emptySet(),
    selectedCourse: String?,
    availableCourses: List<com.avoqado.pos.pos.data.model.ServiceCourseSnapshot>,
    hideSent: Boolean,
    isSending: Boolean,
    onToggleHideSent: () -> Unit,
    onSelectCourse: (String?) -> Unit,
    onAddCourse: () -> Unit,
    onUrgent: (() -> Unit)? = null,
    onRemovePending: (String) -> Unit,
    onEditNote: (String) -> Unit = {},
    /** hz:0dc01bdd:D3: cómo se entrega la cuenta (null = no se sabe) y la nota nueva de un renglón tras tocar su «Para llevar». */
    tipo: String? = null,
    onNota: (String, String?) -> Unit = { _, _ -> },
    /** hz:3d4be3d8:D3: «Quitar» (true) o «Volver a poner» el descuento automático de un renglón sin enviar. */
    onCambiarAutomatico: (String, Boolean) -> Unit = { _, _ -> },
    onCycleSeat: (String) -> Unit = {},
    onSentItemTap: (OrderDetailItem) -> Unit,
    onCourseMenu: (String?, String) -> Unit = { _, _ -> },
    pendingCount: Int,
    pendingTotalCents: Int,
    saldo: TableOrderViewModel.SaldoDeMesa,
    saldoDeMesaConocido: Boolean,
    /** Lo que se ve es toda la cuenta (ver `TableOrderViewModel.cuentaCompletaAqui`). */
    cuentaCompletaAqui: Boolean,
    /** Se está leyendo la cuenta o hay un cambio propio en vuelo. */
    cargandoCuenta: Boolean,
    /** 9b / B2b: ya se cobró aquí y falta subirla; el aviso del toque (ver `TableOrderViewModel.motivoCobradaAqui`). Null = no. */
    motivoCobradaAqui: String? = null,
    /** La pantalla está pasando a otra cuenta: «Pagar» apagado, y un toque empezado antes no cuenta. */
    cambiandoDeCuenta: Boolean = false,
    /** A3: por qué «Pagar» sigue en gris sin cargos a la vista (ver `TableOrderViewModel.motivoParaNoPagarSinCargos`). */
    motivoSinCargos: String = motivoSinArticulos(cuentaCompletaAqui, cargandoCuenta),
    onEnviar: () -> Unit,
    /**
     * Un botón gris SIN explicación es un toque mudo: el mesero no sabe si la app
     * falló o si le falta un paso. Todo CTA deshabilitado aquí sigue siendo
     * tappable y dice POR QUÉ. Mismo criterio que los ActionPill.
     */
    onBlocked: (String) -> Unit = {},
    /** Por qué el botón de imprimir la pre-cuenta no está disponible (null = sí). */
    printBlockedReason: String? = null,
    blockedNotice: String? = null,
    onDismissNotice: () -> Unit = {},
    onReviewPayment: (() -> Unit)? = null,
    /** Ícono de impresora junto a Pagar/Guardar (Square) — imprime la pre-cuenta. */
    onPrintCuenta: () -> Unit = {},
    onPagar: () -> Unit,
    onGuardar: () -> Unit,
) {
    val sentItems = check?.items.orEmpty()
    val hasPending = pendingLines.isNotEmpty()
    // Pagar e imprimir usan lo que se cobra (el saldo del VM); las filas de arriba explican de dónde sale.
    val subtotalCents = saldo.porPagarCents
    val itemCount = sentItems.sumOf { it.quantity } + pendingCount + queuedLines.sumOf { it.item.quantity }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(AvoqadoTheme.spacing.md),
        ) {
            if (isLoadingCheck && check == null) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(AvoqadoTheme.spacing.lg),
                    horizontalArrangement = Arrangement.Center,
                ) { CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp) }
            }
            // D3 (11-nov): sin leer la cuenta, aquí no se ve lo que pidió otro aparato; «Subtotal (0)» la hacía parecer vacía
            // y la cajera recapturó todo. Se dice, y que lo que se agregue SE SUMA. También con una copia vieja vacía (Codex r1).
            if (cuentaSinNadaALaVista(cuentaCompletaAqui, sentItems.size, cargandoCuenta)) {
                Text(
                    text = "La cuenta todavía no se puede leer del servidor, así que aquí no se ve lo que ya tiene. " +
                        "Lo que agregues se suma a esa cuenta.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.md),
                )
            }

            // ── Gray card: what the kitchen already has ──────────────────
            if (sentItems.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = AvoqadoTheme.spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Ocultar productos enviados a la cocina",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(checked = hideSent, onCheckedChange = { onToggleHideSent() })
                }
                if (!hideSent) {
                    SentCard(sentItems = sentItems, descuentos = check?.discounts.orEmpty(), onSentItemTap = onSentItemTap, onCourseMenu = onCourseMenu)
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                }
            }

            // ── Offline: rondas impresas esperando sincronizar ───────────
            val (lineasRechazadas, porSincronizar) = queuedLines.partition { linea ->
                rondasRechazadas.any { linea.externalId?.startsWith("sync:$it:") == true }
            }
            if (porSincronizar.isNotEmpty()) {
                QueuedRoundsCard(queuedLines = porSincronizar, onCourseMenu = onCourseMenu)
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
            }
            if (lineasRechazadas.isNotEmpty()) {
                QueuedRoundsCard(queuedLines = lineasRechazadas, rechazada = true)
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
            }

            // ── White card: pending course slots ─────────────────────────
            PendingCard(
                pendingLines = pendingLines,
                selectedCourse = selectedCourse,
                availableCourses = availableCourses,
                onSelectCourse = onSelectCourse,
                onAddCourse = onAddCourse,
                onUrgent = onUrgent,
                onRemovePending = onRemovePending,
                onEditNote = onEditNote,
                tipo = tipo.takeUnless { isSending }, // lo que ya se está mandando no se cambia
                onNota = onNota,
                onCambiarAutomatico = onCambiarAutomatico.takeUnless { isSending },
                onCycleSeat = onCycleSeat,
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))

            // Subtotal (N) + Total — Square shows both on the check card.
            Row(modifier = Modifier.fillMaxWidth().padding(horizontal = AvoqadoTheme.spacing.xs)) {
                Text(
                    text = "Subtotal (${articulosEnElSubtotal(check)})",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = textoSubtotalDeMesa(check),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            // 19-oct (founder): lo sin mandar no está en el saldo del servidor; sin esta fila la mesa marcaba $0.00.
            if (hasPending) FilaDeSaldo("Sin mandar ($pendingCount)", "+" + centsDisplay(pendingTotalCents))
            check?.takeIf { it.discountAmount > 0 }?.let { c ->
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xs))
                Row(modifier = Modifier.fillMaxWidth().padding(horizontal = AvoqadoTheme.spacing.xs)) {
                    Text(
                        text = "Descuentos",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Success,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "-" + centsDisplay(kotlin.math.round(c.discountAmount * 100).toInt()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Success,
                    )
                }
            }
            // Cobros por servicio: SUMAN (ingreso gravable), por eso van con "+"
            // y sin el verde de descuento.
            // hz:28d26371:D2: los de una mesa sin red, que no tiene cheque, los dice su saldo.
            (check?.let { kotlin.math.round(it.serviceChargeAmount * 100).toInt() } ?: saldo.cargosCents).takeIf { it > 0 }?.let { cargosCents ->
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xs))
                Row(modifier = Modifier.fillMaxWidth().padding(horizontal = AvoqadoTheme.spacing.xs)) {
                    Text(
                        text = "Cobros por servicio",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "+" + centsDisplay(cargosCents),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            // 19-oct (founder «si asi»): «Total» es la cuenta completa; con abonos, «Ya pagado»/«Por pagar» con los mismos números
            // del servidor que imprime la pre-cuenta (decisión del 12-oct). Antes «Total» era el saldo: «Total $137» sin decir de qué.
            // A2 (ensayo 16-nov): sin leer la cuenta y sin nada de ella a la vista, el último total del plano ($25) ya no es la cuenta
            // (otra tablet le agregó sin internet): «Saldo por confirmar», igual que el aviso de arriba. Sólo el texto; el cobro no cambia.
            val conocido = saldoDeMesaConocido && saldo.confirmado && !cuentaSinNadaALaVista(cuentaCompletaAqui, sentItems.size, cargandoCuenta)
            val mostrado = saldo.conSinMandar(pendingTotalCents)
            val conAbonos = conocido && saldo.pagadoCents > 0
            FilaDeSaldo("Total", if (conocido) centsDisplay(mostrado.totalCents) else "Saldo por confirmar", fuerte = !conAbonos)
            if (conAbonos) {
                FilaDeSaldo("Ya pagado", "-" + centsDisplay(mostrado.pagadoCents), color = Success)
                FilaDeSaldo("Por pagar", centsDisplay(mostrado.porPagarCents), fuerte = true)
            }
        }

        // ── CTA hierarchy swap (Square) ─────────────────────────────────
        HorizontalDivider()
        val motivoCancelada = motivoDeCuentaCancelada(check)
        if (blockedNotice != null) {
            Box(modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.sm)) {
                BlockedNoticeCard(blockedNotice, onDismissNotice, onReviewPayment)
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val apilados = maxWidth < PANEL_DE_BOTONES_APILADOS // «Guardar» baja a su fila: quien lo toca de memoria no abre el cobro
            val angosta = AvoqadoTheme.adaptive.sizeClass == AvoqadoAdaptiveSizeClass.Compact || maxWidth < PANEL_DE_DOS_MITADES
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.lg),
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                maxItemsInEachRow = if (apilados) 2 else 3,
            ) {
                if (hasPending) {
                    BlockedTapOverlay(
                        reason = motivoCancelada ?: if (isSending) TableOrderViewModel.PAGAR_EN_VUELO else TableOrderViewModel.PRIMERO_ENVIA_PARA_COBRAR,
                        onBlocked = onBlocked,
                        modifier = Modifier.weight(0.35f),
                    ) {
                        OutlinedButton(
                            onClick = onPagar,
                            enabled = false,
                            modifier = Modifier.fillMaxWidth().height(AvoqadoTheme.dimensions.buttonLarge),
                            shape = RoundedCornerShape(50),
                        ) { Text("Pagar") }
                    }
                    PrimaryButton(
                        text = if (isSending) "Enviando..." else "Enviar",
                        onClick = { if (!isSending) onEnviar() },
                        enabled = !isSending,
                        modifier = Modifier.weight(0.65f),
                    )
                } else {
                    // Square: ícono de impresora a la izquierda de los CTAs.
                    // Se ve deshabilitado, pero sigue siendo tappable para poder
                    // decir POR QUÉ. Sin impresora configurada el botón lucía
                    // activo y el toque no hacía nada visible.
                    val printBlocked = printBlockedReason
                        ?: "Aún no hay nada que imprimir: esta cuenta no tiene cargos."
                            .takeIf { subtotalCents <= 0 }
                    BlockedTapOverlay(
                        reason = printBlocked,
                        onBlocked = onBlocked,
                    ) {
                        OutlinedIconButton(
                            onClick = onPrintCuenta,
                            enabled = printBlocked == null,
                            modifier = Modifier.size(AvoqadoTheme.dimensions.buttonLarge),
                            shape = RoundedCornerShape(50),
                        ) {
                            Icon(Icons.Outlined.Print, contentDescription = "Imprimir cuenta")
                        }
                    }
                    // 🔴 Una cuenta en \$0 POR DESCUENTO sí se puede cobrar.
                    //
                    // Antes se bloqueaba con "todavía no tiene cargos" — que además
                    // era falso: la cuenta tenía artículos, el total era 0 porque el
                    // descuento se los comía. La única salida era anularla, y una
                    // anulación NO es lo mismo que una venta con 100% de descuento:
                    // el producto salió del almacén y la promoción no queda
                    // registrada en ningún lado.
                    //
                    // Se distingue por los artículos, no por el importe.
                    val sinCargos = itemCount <= 0
                    // Sin leer la cuenta al día, «sin artículos» no es «sin cargos» (D3, 11-nov): sigue bloqueado, con la verdad.
                    // 9b: ya cobrada aquí sin internet, no se ofrece cobrarla otra vez.
                    val motivoParaNoPagar = motivoCancelada
                        ?: motivoSinCargos.takeIf { sinCargos }
                        ?: motivoCobradaAqui
                        ?: CUENTA_SE_ACTUALIZA.takeIf { cambiandoDeCuenta }
                    // `key`: tras cambiar de cuenta es otro botón. Apagarlo y prenderlo no cancelaba el toque que ya había empezado, y cobraba la otra.
                    key(cambiandoDeCuenta) {
                        BlockedTapOverlay(
                            reason = motivoParaNoPagar,
                            onBlocked = onBlocked,
                            // En un panel angosto, a la mitad, «Pagar $65.00» se partía en dos renglones: ahí toma todo lo que sobra (hz:9a3fa1e1:D4).
                            modifier = Modifier.weight(if (angosta) 1f else 0.5f),
                        ) {
                            PrimaryButton(
                                text = if (motivoCancelada != null) "Cancelada" else textoDePagar(motivoCobradaAqui,
                                    conImporte = saldoDeMesaConocido && !cuentaSinNadaALaVista(cuentaCompletaAqui, sentItems.size, cargandoCuenta), subtotalCents),
                                onClick = onPagar,
                                enabled = motivoParaNoPagar == null,
                                modifier = Modifier.fillMaxWidth(),
                                horizontalPadding = if (angosta) AvoqadoTheme.spacing.md else AvoqadoTheme.adaptive.primaryButtonHorizontalPadding,
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = onGuardar,
                        modifier = (if (angosta && !apilados) Modifier else Modifier.weight(0.5f)).height(AvoqadoTheme.dimensions.buttonLarge),
                        shape = RoundedCornerShape(50),
                        contentPadding = if (angosta) PaddingValues(horizontal = AvoqadoTheme.spacing.lg) else ButtonDefaults.ContentPadding,
                    ) { Text("Guardar") }
                }
            }
        }
    }
}

/** Lo que dice el botón de cobrar de la cuenta. Sin un importe seguro, nunca enseña uno. PURA. */
internal fun textoDePagar(motivoCobradaAqui: String?, conImporte: Boolean, porPagarCents: Int): String = when {
    motivoCobradaAqui != null -> "Ya pagada"
    conImporte -> "Pagar ${centsDisplay(porPagarCents)}"
    else -> "Pagar"
}

/** D3 (11-nov) y A2 (16-nov): la cuenta no se pudo leer y aquí no se ve nada de ella: ni su total ni lo que ya tiene. PURA. */
internal fun cuentaSinNadaALaVista(cuentaCompletaAqui: Boolean, renglonesALaVista: Int, cargando: Boolean): Boolean =
    !cuentaCompletaAqui && renglonesALaVista == 0 && !cargando

@Composable
private fun EncabezadoDelTiempo(label: String, onMenu: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        // Menú por tiempo de Square: ¡Listo! / Repetir.
        Icon(
            Icons.Filled.MoreHoriz,
            contentDescription = "Acciones del tiempo",
            modifier = Modifier
                .size(20.dp)
                .clickable(onClick = onMenu),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Sent blocks: agrupados por RONDA (course + hora de envío), divisor negro entre grupos. */
@Composable
private fun SentCard(
    sentItems: List<OrderDetailItem>,
    descuentos: List<com.avoqado.pos.tables.data.AppliedOrderDiscount>,
    onSentItemTap: (OrderDetailItem) -> Unit,
    onCourseMenu: (String?, String) -> Unit = { _, _ -> },
) {
    // RONDA = la unidad de agrupación (modelo Square verificado en el POS real):
    // cada Enviar repite el encabezado del tiempo con SU propia hora — líneas
    // idénticas de rondas distintas nunca se fusionan. sentToKitchenAt agrupa
    // exacto; filas viejas (null) caen a createdAt truncado al minuto para no
    // partir una ronda por los ms que separan sus create.
    val groups = sentItems
        .groupBy { item ->
            val round = parseIsoMs(item.sentToKitchenAt)
                ?: parseIsoMs(item.createdAt)?.let { it / 60000 * 60000 }
            item.course to round
        }
        .entries
        .sortedBy { (key, _) -> key.second ?: Long.MAX_VALUE }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)),
    ) {
        groups.forEachIndexed { index, (key, items) ->
            val course = key.first
            if (index > 0) {
                HorizontalDivider(thickness = 2.dp, color = MaterialTheme.colorScheme.onSurface)
            }
            Column(modifier = Modifier.padding(AvoqadoTheme.spacing.md)) {
                val sentAt = key.second
                val label = items.firstOrNull()?.serviceCourse?.label ?: course ?: "Inmediato"
                EncabezadoDelTiempo(label) { onCourseMenu(course, label) }
                sentAt?.let {
                    Text(
                        text = if (items.any { item -> item.serviceCourse?.preparationVersion == 1 })
                            "Comanda registrada a las ${timeDisplay(it)} · Consulta preparación"
                        else "Enviado a la cocina a las ${timeDisplay(it)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xs))
                items.forEach { item ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !item.isCortesia) { onSentItemTap(item) }
                            .padding(vertical = 3.dp),
                    ) {
                        Text("${item.quantity}×", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(item.productName ?: "Producto", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            ResumenDePeso(item.resumenDePeso)
                            ExtrasDelRenglon(item)
                            descuentos.filter { it.itemId == item.id }.forEach { LineaDeRebaja(it.name, it.amount.aCentavos()) }
                            item.notes?.takeIf { it.isNotBlank() }?.let {
                                Text(
                                    text = "Nota: $it",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFFFF9500),
                                )
                            }
                            item.seat?.let { seatN ->
                                Text(
                                    text = "Asiento $seatN",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (item.isCortesia) {
                                Text(
                                    text = "Cortesía" + (item.cortesiaReason?.let { " · $it" } ?: ""),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Success,
                                )
                            }
                        }
                        Text(
                            text = formatMoney(item.total),
                            color = if (item.isCortesia) Success else MaterialTheme.colorScheme.onSurface,
                            textDecoration = if (item.isCortesia) TextDecoration.LineThrough else null,
                        )
                    }
                }
            }
        }
    }
}

/** Pending slots: every course always visible; the selected one gets the black
 *  outline AND expands with its lines; "Más platos" appends numbered slots. */
@Composable
private fun PendingCard(
    pendingLines: List<TableOrderViewModel.PendingLine>,
    selectedCourse: String?,
    availableCourses: List<com.avoqado.pos.pos.data.model.ServiceCourseSnapshot>,
    onSelectCourse: (String?) -> Unit,
    onAddCourse: () -> Unit,
    onUrgent: (() -> Unit)? = null,
    onRemovePending: (String) -> Unit,
    onEditNote: (String) -> Unit = {},
    tipo: String? = null,
    onNota: (String, String?) -> Unit = { _, _ -> },
    /** null = la ronda se está mandando: el descuento se lee, sin botón. */
    onCambiarAutomatico: ((String, Boolean) -> Unit)?,
    onCycleSeat: (String) -> Unit = {},
) {
    // hz:0dc01bdd:D3: junto al nombre sólo donde sobra ancho (el panel es media pantalla); en un teléfono o una tableta chica, debajo.
    val pastillaAlLado = AvoqadoTheme.adaptive.sizeClass == AvoqadoAdaptiveSizeClass.Expanded
    val allCourses: List<String?> = (availableCourses.map { it.legacyCourse } + pendingLines.map { it.course }).distinct()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
            .padding(AvoqadoTheme.spacing.xs),
    ) {
        allCourses.forEach { course ->
            val isSelected = selectedCourse == course
            val lines = pendingLines.filter { it.course == course }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(2.dp)
                    .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                    .then(
                        if (isSelected) {
                            Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                        } else {
                            Modifier
                        },
                    )
                    .clickable { onSelectCourse(course) }
                    .padding(AvoqadoTheme.spacing.md),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = lines.firstOrNull()?.item?.serviceCourse?.label ?: course ?: availableCourses.firstOrNull { it.kind == "IMMEDIATE" }?.label ?: "Inmediato",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = if (lines.isEmpty()) "No enviado" else com.avoqado.pos.core.util.Plurales.articulos(lines.sumOf { it.item.quantity }),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (isSelected && lines.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xs))
                    lines.forEach { line ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("${line.item.quantity}×", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
                            // Los componentes de un combo viajan como paquete y su nota no llegaría: no se anotan.
                            Column(modifier = Modifier.weight(1f).clickable(enabled = line.item.promotionInstanceId == null) { onEditNote(line.item.id) }) {
                                Text(line.item.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                ResumenDePeso(line.item.weightSummary)
                                line.item.itemNote?.takeIf { it.isNotBlank() }?.let {
                                    Text(
                                        text = "Nota: $it",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFFFF9500),
                                    )
                                }
                                line.item.modifiersSummaryEnCaja?.let {
                                    Text(
                                        text = it,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (line.item.isCortesia) {
                                    Text(
                                        text = "Cortesía" + (line.item.cortesiaReason?.let { " · $it" } ?: ""),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (!pastillaAlLado) PastillaDelProducto(line.item, tipo, { onNota(line.item.id, it) }, Modifier.padding(vertical = AvoqadoTheme.spacing.xs))
                            }
                            if (pastillaAlLado) PastillaDelProducto(line.item, tipo, { onNota(line.item.id, it) }, Modifier.padding(horizontal = AvoqadoTheme.spacing.sm))
                            // Asiento (Square seats): chip que cicla — → A1 → ... → An.
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(
                                        if (line.seat != null) MaterialTheme.colorScheme.onSurface
                                        else MaterialTheme.colorScheme.surfaceVariant,
                                    )
                                    .clickable { onCycleSeat(line.item.id) }
                                    .padding(horizontal = AvoqadoTheme.spacing.sm, vertical = 3.dp),
                            ) {
                                Text(
                                    text = line.seat?.let { "A$it" } ?: "A—",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (line.seat != null) MaterialTheme.colorScheme.surface
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
                            // El de lista, como en Cobrar y como ya enviado: la rebaja se lee en su propia línea (hz:3d4be3d8:D3).
                            Text(text = centsDisplay(line.item.grossPrice))
                            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = "Quitar",
                                modifier = Modifier
                                    .size(18.dp)
                                    .clickable { onRemovePending(line.item.id) },
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        AutomaticoEnElDetalle(line.item, onCambiarAutomatico?.let { cambiar -> { quitar -> cambiar(line.item.id, quitar) } }, enElRenglon = true)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(AvoqadoTheme.spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
            TextButton(onClick = onAddCourse, modifier = Modifier.weight(1f).heightIn(min = 52.dp)) {
                Text("Configurar tiempos", style = MaterialTheme.typography.bodyMedium)
            }
            onUrgent?.let { send ->
                OutlinedButton(onClick = send, modifier = Modifier.weight(1f).heightIn(min = 52.dp)) {
                    Text("Enviar urgente", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

// MARK: - Search bar (simplified pill, table mode)

/**
 * Pantalla angosta (hz:9a3fa1e1:D4): «Productos», «Combos y paquetes» y la lupa en un solo renglón, como la Square Handheld. El campo «Buscar»
 * de la tableta aquí se comía el alto de una fila de productos, y al tocarlo se abre de todos modos la pantalla del buscador.
 */
@Composable
internal fun PestanasDelMenuAngosto(enCombos: Boolean, onCombos: (Boolean) -> Unit, onBuscar: () -> Unit) {
    Row(modifier = Modifier.fillMaxWidth().padding(horizontal = AvoqadoTheme.spacing.xs), verticalAlignment = Alignment.CenterVertically) {
        listOf("Productos" to false, "Combos y paquetes" to true).forEach { (texto, combos) ->
            val elegida = enCombos == combos
            TextButton(
                onClick = { onCombos(combos) },
                modifier = Modifier.semantics { selected = elegida },
                colors = ButtonDefaults.textButtonColors(
                    contentColor = if (elegida) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            ) { Text(texto, fontWeight = if (elegida) FontWeight.Bold else FontWeight.Normal) }
        }
        Spacer(modifier = Modifier.weight(1f))
        if (!enCombos) IconButton(onClick = onBuscar) { Icon(Icons.Filled.Search, contentDescription = "Buscar") }
    }
}

/**
 * Pantalla angosta (hz:9a3fa1e1:D4): a qué tiempo entra lo que se toca, a la mano abajo del menú, como la Square Handheld. Antes había que abrir
 * la cuenta, tocar el tiempo y cerrarla. En tableta los tiempos ya están a la vista, en la cuenta.
 */
@Composable
internal fun TiemposDelMenuAngosto(
    disponibles: List<com.avoqado.pos.pos.data.model.ServiceCourseSnapshot>,
    elegido: String?,
    aviso: String?,
    onElegir: (String?) -> Unit,
) {
    val inmediato = disponibles.firstOrNull { it.kind == "IMMEDIATE" }?.label ?: "Inmediato"
    val tiempos = (disponibles.map { it.legacyCourse } + elegido).distinct()
    if (tiempos.size < 2) return
    aviso?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.lg))
    }
    FloorAreaTabs(
        tabs = tiempos.map { FloorTab(key = it.orEmpty(), title = it ?: inmediato, floorShape = null) },
        activeKey = elegido.orEmpty(),
        onSelect = { onElegir(it.ifEmpty { null }) },
        modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.sm),
    )
}

@Composable
private fun TableSearchBar(onSearchTap: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AvoqadoTheme.spacing.xl, vertical = AvoqadoTheme.spacing.md),
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .clickable(onClick = onSearchTap)
                .padding(horizontal = AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Filled.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
            Text(
                text = "Buscar",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// MARK: - Helpers

/**
 * El "por qué está gris". Se renderiza en AMBAS pestañas (Cuenta y Acciones):
 * vivía solo en Acciones, así que tocar un CTA bloqueado desde la Cuenta
 * escribía el motivo en un sitio que el mesero nunca veía — un toque mudo
 * con más pasos. Persistente: se queda hasta que lo cierren.
 */
@Composable
private fun BlockedNoticeCard(motivo: String?, onDismiss: () -> Unit, onReviewPayment: (() -> Unit)?) {
    motivo ?: return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.secondaryContainer)
            .clickable(onClick = onDismiss)
            .padding(AvoqadoTheme.spacing.md),
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = motivo,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.weight(1f),
        )
        if (onReviewPayment != null) {
            TextButton(onClick = onReviewPayment) { Text("Revisar") }
        } else {
            Text(
                text = "Entendido",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}

/**
 * Deja tappable un control deshabilitado para poder decir POR QUÉ lo está.
 * La capa va DESPUÉS del contenido: un botón `enabled=false` consume el
 * pointer, así que el overlay tiene que quedar encima para recibir el toque.
 */
@Composable
private fun BlockedTapOverlay(
    reason: String?,
    onBlocked: (String) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(modifier = modifier) {
        content()
        if (reason != null) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { onBlocked(reason) },
            )
        }
    }
}

private fun checkTotalCents(check: OrderDetail?): Int =
    check?.let { kotlin.math.round(it.total * 100).toInt() } ?: 0

private fun centsDisplay(cents: Int): String = formatMoneyFromCents(cents)

private fun parseIsoMs(iso: String?): Long? {
    if (iso.isNullOrBlank()) return null
    return try {
        Instant.parse(iso).toEpochMilli()
    } catch (_: Exception) {
        try {
            OffsetDateTime.parse(iso).toInstant().toEpochMilli()
        } catch (_: Exception) {
            null
        }
    }
}

/** Hora del NEGOCIO, no la del aparato: una tablet con la zona mal puesta pintaría
 *  "Enviado a la cocina" con horas de diferencia. */
private fun timeDisplay(epochMs: Long): String =
    Instant.ofEpochMilli(epochMs).let { com.avoqado.pos.core.util.VenueTimeZone.at(it) }
        .format(DateTimeFormatter.ofPattern("HH:mm"))

/** "0:45" elapsed since [iso] — same format the floor canvas uses. */
private fun elapsedSince(iso: String?, nowMs: Long): String? {
    val start = parseIsoMs(iso) ?: return null
    val minutes = ((nowMs - start).coerceAtLeast(0L) / 60_000L).toInt()
    return "${minutes / 60}:${String.format(Locale.US, "%02d", minutes % 60)}"
}

// MARK: - Propiedad de mesa (read-only)

/** Banner "Mesa de {mesero} — solo lectura". Informativo, no bloqueante (naranja
 *  suave, nunca modal): las acciones ya están gateadas y el server refuerza. */
@Composable
internal fun ReadOnlyOwnershipBanner(ownerName: String?, puedeCobrar: Boolean = false) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
    ) {
        Icon(
            Icons.Outlined.Lock,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            // 🔴 "Solo lectura" a secas MIENTE cuando el cajero sí puede cobrarla:
            // esconde la única acción que le queda y lo manda a buscar al gerente.
            text = if (puedeCobrar) {
                "Mesa de ${ownerName ?: "otro mesero"} — puedes cobrarla, no editarla"
            } else {
                "Mesa de ${ownerName ?: "otro mesero"} — solo lectura"
            },
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// MARK: - Offline: rondas esperando sincronizar

/** Rondas enviadas SIN red: ya se imprimieron en cocina y viven en el outbox.
 *  Relojito, nunca error — offline es estado normal, no falla. */
@Composable
internal fun QueuedRoundsCard(queuedLines: List<TableOrderViewModel.PendingLine>, rechazada: Boolean = false,
    onCourseMenu: (String?, String) -> Unit = { _, _ -> }) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AvoqadoTheme.spacing.md))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(AvoqadoTheme.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
        ) {
            // hz:61702e3d:D3: una ronda rechazada no va a sincronizar; lo dice y dice quién la resuelve (no es la cuenta del servidor).
            Icon(
                if (rechazada) Icons.Default.ErrorOutline else Icons.Default.Schedule,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = if (rechazada) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = when {
                    rechazada -> "El servidor rechazó esta ronda: un gerente la revisa en Operaciones por revisar"
                    queuedLines.any { it.item.serviceCourse?.preparationVersion == 1 } -> "Comanda registrada — por sincronizar"
                    else -> "Por sincronizar — enviado a cocina"
                },
                style = MaterialTheme.typography.labelMedium,
                color = if (rechazada) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // hz:ffa5d034:D4 y hz:f9598584:D1: cada tiempo trae el mismo «…» que lo ya enviado, también el que se libera por producto. Sin él, lo rechazado.
        if (rechazada) queuedLines.forEach { QueuedLineRow(it) }
        else queuedLines.groupBy { it.tiempoEnLaCuenta }.forEach { (course, lines) ->
            // Un importe suelto no va a cocina: su «…» no tendría nada que liberar, marchar ni repetir (Codex r1 #8).
            if (lines.none { it.item.type is com.avoqado.pos.pos.data.model.CartItemType.ProductItem }) return@forEach lines.forEach { QueuedLineRow(it) }
            val label = lines.first().item.serviceCourse?.label ?: course ?: "Inmediato"
            EncabezadoDelTiempo(label) { onCourseMenu(course, label) }
            lines.forEach { QueuedLineRow(it, conTiempo = false) }
        }
    }
}

@Composable
private fun QueuedLineRow(line: TableOrderViewModel.PendingLine, conTiempo: Boolean = true) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "${line.item.quantity}× ${line.item.name}" +
                    (com.avoqado.pos.tables.data.kitchenCourseLabel(line.item.serviceCourse, line.course)?.takeIf { conTiempo }?.let { " · $it" } ?: ""),
                style = MaterialTheme.typography.bodyMedium,
            )
            ResumenDePeso(line.item.weightSummary)
            line.item.modifiersSummaryEnCaja?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // La nota («sin aceite») también se ve mientras la ronda espera la red, igual que antes y después de enviarla.
            line.item.itemNote?.takeIf { it.isNotBlank() }?.let {
                Text(
                    text = "Nota: $it",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFFF9500),
                )
            }
            if (line.item.isCortesia) {
                Text(
                    text = "Cortesía" + (line.item.cortesiaReason?.let { " · $it" } ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LineaDelAutomatico(line.item)
        }
        Text(
            text = centsDisplay(line.item.grossPrice),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// MARK: - Right-panel tabs (Square: Cuenta · Acciones)

internal enum class PanelTab(val label: String) { CUENTA("Cuenta"), ACCIONES("Acciones"), CLIENTE("Cliente") }

@Composable
internal fun PanelTabsRow(selected: PanelTab, onSelect: (PanelTab) -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(AvoqadoTheme.dimensions.touchTarget)
            .background(MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        HorizontalDivider(
            modifier = Modifier.align(Alignment.BottomCenter),
            thickness = 0.5.dp,
            color = MaterialTheme.colorScheme.outlineVariant,
        )

        Row(
            modifier = Modifier
                .fillMaxHeight()
                .padding(horizontal = AvoqadoTheme.spacing.md),
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs),
        ) {
            PanelTab.entries.forEach { tab ->
                val isSelected = selected == tab
                val contentColor by animateColorAsState(
                    targetValue = if (isSelected) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    animationSpec = tween(durationMillis = 150),
                    label = "panel_tab_content",
                )
                val indicatorColor by animateColorAsState(
                    targetValue = if (isSelected) MaterialTheme.colorScheme.onSurface else Color.Transparent,
                    animationSpec = tween(durationMillis = 150),
                    label = "panel_tab_indicator",
                )

                Box(
                    modifier = Modifier
                        .widthIn(min = AvoqadoTheme.dimensions.touchTarget * 2) // con la letra grande crece: decía «Accione» (hz:9a3fa1e1:D4)
                        .fillMaxHeight()
                        .clip(MaterialTheme.shapes.small) // en píldora, las orillas se comían las puntas de la rayita
                        .clickable { onSelect(tab) },
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        modifier = Modifier
                            .width(IntrinsicSize.Max)
                            .fillMaxHeight(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Spacer(modifier = Modifier.weight(1f))
                        Text(
                            text = tab.label,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            color = contentColor,
                            maxLines = 1,
                        )
                        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xs))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(2.dp)
                                .clip(RoundedCornerShape(50))
                                .background(indicatorColor),
                        )
                    }
                }
            }
        }
    }
}

// MARK: - El cambio por entregar (hz:52819893:D7)

internal const val PRIMERO_ENTREGA_EL_CAMBIO = "Primero entrega el cambio y toca «Listo»."

/**
 * hz:52819893:D7: el MISMO aviso del cobro («Entrega el cambio $10» y su «Listo») en la cuenta de la mesa, para el cambio que el
 * cobro dejó sin «Listo» (p. ej. la cajera tocó «Volver a Mesas»). Va arriba, sin tapar la cuenta; sin cambios no pinta nada.
 *
 * Codex D7 r1: aquí SIEMPRE dice a quién le toca (#1): fuera del cobro la cajera ya no tiene el pago enfrente, y sin red la cuenta
 * leída puede no traer los abonos. Y nunca pasa de la mitad del alto disponible, con desplazamiento (#2): en una pantalla baja
 * (la N86 en horizontal) varios cambios se comían la cuenta; así «Listo», las pestañas y la cuenta siempre se alcanzan.
 */
@Composable
internal fun AvisoDelCambioDeLaCuenta(
    cambios: List<com.avoqado.pos.payment.presentation.PaymentFlowViewModel.CambioDeMesa>,
    onListo: (List<com.avoqado.pos.payment.presentation.PaymentFlowViewModel.CambioDeMesa>) -> Unit,
) {
    if (cambios.isEmpty()) return
    androidx.compose.foundation.layout.BoxWithConstraints(
        Modifier.padding(horizontal = AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.sm),
    ) {
        val tope = if (maxHeight == androidx.compose.ui.unit.Dp.Infinity) Modifier
            else Modifier.heightIn(max = maxHeight / 2).verticalScroll(rememberScrollState())
        Box(tope) {
            com.avoqado.pos.payment.presentation.CambioConfirmadoDeMesa(cambios, pagosDeLaCuenta = Int.MAX_VALUE) { onListo(cambios) }
        }
    }
}

// MARK: - Acciones panel (level 1 — only actions that actually work today;
// Mover/Asignar/Cortesía-de-cuenta land with their server endpoints)

@Composable
internal fun TableActionsPanel(
    hasPending: Boolean,
    hasSent: Boolean,
    /** «Volver a imprimir pedido»: lo de la cuenta O una ronda que sigue en la cola sin red (na13e014). */
    puedeReimprimir: Boolean = hasSent,
    /** Hay algo que separar: líneas del server O enviadas sin red (externalId). */
    canSeparar: Boolean = hasSent,
    /** Por qué no se puede separar: distingue "nada enviado" de "un solo artículo". */
    separarBlockedReason: String = "Primero envía a cocina lo que quieras separar.",
    /** hz:14c40593:D4: sólo en una cuenta que se separó de otra; null = no hay nada que deshacer. */
    onDeshacer: (() -> Unit)? = null,
    /** Deshaciendo AHORA, como [isReprinting]: sigue a la vista aunque la pantalla ya haya pasado a la original. */
    deshaciendo: Boolean = false,
    motivoParaNoDeshacer: String? = null,
    motivoParaNoCancelar: String? = null,
    motivoParaNoFusionar: String? = null,
    /** No se pudo leer la cuenta: «primero envía…» invitaría a recapturar lo que ya tiene (D3, 11-nov). */
    cuentaSinLeer: Boolean = false,
    /** Sin conexión: cambia el motivo del bloqueo y pinta el ícono de nube. */
    isOffline: Boolean = false,
    /** hz:52819893:D7: hay un cambio por entregar a la vista: «Dividir la cuenta» espera a «Listo». */
    cambioPorEntregar: Boolean = false,
    /** Se dispara al tocar un botón gris, con el motivo en lenguaje de mesero. */
    onBlocked: (String) -> Unit = {},
    /** Motivo del último botón gris tocado. Persiste hasta cerrarlo. */
    blockedNotice: String? = null,
    onDismissNotice: () -> Unit = {},
    onReviewPayment: (() -> Unit)? = null,
    onClearPending: () -> Unit,
    onAnular: () -> Unit,
    onPrintPreBill: () -> Unit,
    onReprintComandas: () -> Unit,
    /** Reimprimiendo AHORA: la etiqueta lo dice y el botón no acepta otro toque.
     *  Sin esto, el timeout de una impresora inalcanzable (~10 s) se veía como
     *  que el botón no hacía nada, y el mesero volvía a picarle. */
    isReprinting: Boolean = false,
    onCustomAmount: () -> Unit,
    onMover: () -> Unit = {},
    onAsignar: () -> Unit = {},
    onCompWhole: () -> Unit = {},
    onDividir: () -> Unit = {},
    onNameNotes: () -> Unit = {},
    onCovers: () -> Unit = {},
    onTipoDePedido: () -> Unit = {},
    /** hz:0dc01bdd:D3: false mientras la cuenta no se lee: elegir a ciegas podría cambiar un «Recoger» que ya traía. */
    tipoConocido: Boolean = true,
    onDescuentos: () -> Unit = {},
    onSepararCuenta: () -> Unit = {},
    onOrdenarCarrito: () -> Unit = {},
    onCalculadora: () -> Unit = {},
    onMarcarEntrada: () -> Unit = {},
    onCajaAbierta: () -> Unit = {},
    hasCashDrawer: Boolean = false,
    onEscanear: () -> Unit = {},
    onRecompensas: () -> Unit = {},
    onCobrosServicio: () -> Unit = {},
    onMenus: () -> Unit = {},
    onFusionar: () -> Unit = {},
    hasLoyalty: Boolean = false,
    rewardsBlockedReason: String? = null,
    rewardsBlockedByConnection: Boolean = false,
    /** El toque al botón gris de «Recompensas»: su aviso se marca en el VM para renovarse (Codex android r6 #5). */
    onRewardsBlocked: (String) -> Unit = onBlocked,
    printBlockedReason: String? = null,
) {
    val motivoPreCuenta = motivoPreCuentaEnPanel(hasSent,printBlockedReason)
    Column(modifier = Modifier.fillMaxSize()) {
        // El "por qué está gris" va FIJO encima de la lista y se queda hasta que lo cierren. D653 (12-nov): iba dentro de
        // la lista; en horizontal la lista se desplaza y el aviso de un botón de abajo («Recompensas») salía fuera de la
        // vista: la cajera creía que el toque no hizo nada. Como en «Cuenta», donde el aviso tampoco se desplaza.
        if (blockedNotice != null) {
            Box(modifier = Modifier.padding(start = AvoqadoTheme.spacing.md, end = AvoqadoTheme.spacing.md, top = AvoqadoTheme.spacing.md)) {
                BlockedNoticeCard(blockedNotice, onDismissNotice, onReviewPayment)
            }
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(AvoqadoTheme.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                ActionPill(
                    label = "Quitar productos nuevos",
                    enabled = hasPending,
                    blockedReason = "No hay productos nuevos que quitar.",
                    onBlocked = onBlocked,
                    onClick = onClearPending,
                    modifier = Modifier.weight(1f),
                )
                ActionPill(
                    label = "Mover",
                    enabled = true,
                    onClick = onMover,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                ActionPill(
                    label = "Cancelar cuenta",
                    enabled = motivoParaNoCancelar == null,
                    blockedReason = motivoParaNoCancelar,
                    onBlocked = onBlocked,
                    destructive = true,
                    onClick = onAnular,
                    modifier = Modifier.weight(1f),
                )
                ActionPill(
                    label = "Asignar",
                    enabled = true,
                    onClick = onAsignar,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                ActionPill(
                    label = "Cortesía en la cuenta",
                    enabled = hasSent,
                    blockedReason = if (cuentaSinLeer) CUENTA_SIN_LEER_ESPERA
                        else "Primero envía la ronda a cocina. La cortesía se aplica sobre lo ya enviado.",
                    onBlocked = onBlocked,
                    onClick = onCompWhole,
                    modifier = Modifier.weight(1f),
                )
                ActionPill(
                    label = "Dividir la cuenta",
                    // hz:52819893:D7 (como Codex recibo r4 en el cobro): sus partes iguales cobraban el resto con un recibo sin el
                    // aviso del cambio, y el cliente del abono podía irse sin su cambio. Gris con el motivo, como las demás.
                    enabled = hasSent && !cambioPorEntregar,
                    blockedReason = if (cambioPorEntregar) {
                        PRIMERO_ENTREGA_EL_CAMBIO
                    } else if (isOffline) {
                        "Dividir por puesto necesita internet. Se habilita solo cuando vuelva la señal."
                    } else if (cuentaSinLeer) {
                        CUENTA_SIN_LEER_ESPERA
                    } else {
                        "Primero envía la ronda a cocina."
                    },
                    blockedByConnection = isOffline && !cambioPorEntregar,
                    onBlocked = onBlocked,
                    onClick = onDividir,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                ActionPill(
                    label = "Separar en otra cuenta",
                    enabled = canSeparar,
                    // 🔴 Separar exige AL MENOS DOS artículos: uno se va a la cuenta
                    // nueva y otro tiene que quedarse. Con uno solo, el diálogo abría
                    // y "Separar (0)" NUNCA podía habilitarse — el mesero quedaba en
                    // un callejón sin salida. (Encontrado en la D3, mesa M2.)
                    blockedReason = separarBlockedReason,
                    onBlocked = onBlocked,
                    onClick = onSepararCuenta,
                    modifier = Modifier.weight(1f),
                )
                ActionPill(
                    label = "Fusionar cuentas",
                    enabled = motivoParaNoFusionar == null,
                    blockedReason = motivoParaNoFusionar,
                    onBlocked = onBlocked,
                    onClick = onFusionar,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                ActionPill(
                    label = "Ordenar carrito",
                    enabled = hasPending,
                    blockedReason = "No hay productos nuevos que ordenar.",
                    onBlocked = onBlocked,
                    onClick = onOrdenarCarrito,
                    modifier = Modifier.weight(1f),
                )
                if (onDeshacer == null) Spacer(modifier = Modifier.weight(1f)) else ActionPill(
                    label = if (deshaciendo) "Deshaciendo…" else "Deshacer separación",
                    enabled = motivoParaNoDeshacer == null && !deshaciendo,
                    blockedReason = motivoParaNoDeshacer.takeUnless { deshaciendo },
                    onBlocked = onBlocked,
                    onClick = onDeshacer,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                ActionPill(
                    label = "Imprimir cuenta",
                    enabled = motivoPreCuenta == null,
                    blockedReason = motivoPreCuenta,
                    onBlocked = onBlocked,
                    onClick = onPrintPreBill,
                    modifier = Modifier.weight(1f),
                )
                ActionPill(
                    label = if (isReprinting) "Reimprimiendo…" else "Volver a imprimir comanda",
                    enabled = puedeReimprimir && !isReprinting,
                    blockedReason = if (isReprinting) null else if (cuentaSinLeer) CUENTA_SIN_LEER_ESPERA
                        else "Aún no se ha enviado ninguna comanda a cocina.",
                    onBlocked = onBlocked,
                    onClick = onReprintComandas,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                ActionPill(
                    label = "Escanear",
                    enabled = true,
                    onClick = onEscanear,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.weight(1f))
            }

            Text(
                text = "Detalles",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = AvoqadoTheme.spacing.md),
            )
            HorizontalDivider()
            Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                ActionPill(
                    label = "Nombre y notas",
                    enabled = true,
                    onClick = onNameNotes,
                    modifier = Modifier.weight(1f),
                )
                ActionPill(
                    label = "Conteo de clientes",
                    enabled = true,
                    onClick = onCovers,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                ActionPill(
                    label = TIPO_DE_PEDIDO,
                    enabled = tipoConocido,
                    blockedReason = if (cuentaSinLeer) CUENTA_SIN_LEER_ESPERA else CUENTA_SE_ACTUALIZA,
                    onBlocked = onBlocked,
                    onClick = onTipoDePedido,
                    modifier = Modifier.weight(1f),
                )
                ActionPill(
                    label = "Descuentos",
                    enabled = true,
                    onClick = onDescuentos,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                ActionPill(
                    label = "Recompensas",
                    enabled = hasLoyalty,
                    // El motivo verdadero (motivoSinRecompensas): sin red, sin cliente, programa apagado, pocos puntos o cuenta con
                    // abono. Un solo texto para todo mentía (nube, 12-nov).
                    blockedReason = rewardsBlockedReason
                        ?: "Esta cuenta no tiene puntos para canjear. Agrega el cliente en la pestaña «Cliente».",
                    blockedByConnection = rewardsBlockedByConnection,
                    onBlocked = onRewardsBlocked,
                    onClick = onRecompensas,
                    modifier = Modifier.weight(1f),
                )
                ActionPill(
                    label = "Cobros por servicio",
                    enabled = true,
                    onClick = onCobrosServicio,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                ActionPill(
                    label = "Menús",
                    enabled = true,
                    onClick = onMenus,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.weight(1f))
            }

            Text(
                text = "Otras acciones",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = AvoqadoTheme.spacing.md),
            )
            HorizontalDivider()
            Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                ActionPill(
                    label = "Calculadora",
                    enabled = true,
                    onClick = onCalculadora,
                    modifier = Modifier.weight(1f),
                )
                ActionPill(
                    label = "Importe personalizado",
                    enabled = true,
                    onClick = onCustomAmount,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                ActionPill(
                    label = "Marcar entrada/salida",
                    enabled = true,
                    onClick = onMarcarEntrada,
                    modifier = Modifier.weight(1f),
                )
                ActionPill(
                    label = "Abrir cajón",
                    enabled = hasCashDrawer,
                    blockedReason = "No hay impresora de tickets con cajón en esta caja. Agrégala en Más › Impresoras y cajón.",
                    onBlocked = onBlocked,
                    onClick = onCajaAbierta,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/**
 * 🔴 UX de meseros: un botón gris que NO explica por qué está gris es el peor
 * estado posible. El mesero toca, no pasa nada, y no sabe si está roto, si se
 * equivocó, o si es temporal — y en plena comida no puede ponerse a investigar.
 *
 * Por eso un pill deshabilitado SIGUE siendo tocable: al tocarlo dispara
 * [onBlocked] con el motivo en lenguaje de mesero. Se distinguen dos causas,
 * porque piden reacciones distintas:
 *   - [blockedByConnection] = "espera, vuelve solo"  → ícono de nube tachada
 *   - motivo de estado       = "te falta un paso"    → sin ícono
 */
@Composable
internal fun ActionPill(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    destructive: Boolean = false,
    /** Por qué está gris, en lenguaje de mesero. Null = gris mudo (evitar). */
    blockedReason: String? = null,
    /** True cuando el bloqueo es por falta de internet (pinta el ícono). */
    blockedByConnection: Boolean = false,
    onBlocked: (String) -> Unit = {},
) {
    val contentColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
        destructive -> Color(0xFFD32F2F)
        else -> MaterialTheme.colorScheme.onSurface
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (enabled) 1f else 0.5f))
            .clickable(
                // Deshabilitado PERO tocable si hay motivo: el toque explica.
                enabled = enabled || blockedReason != null,
                onClick = { if (enabled) onClick() else blockedReason?.let(onBlocked) },
            )
            // Con uno o con dos renglones mide lo mismo: en un teléfono «Volver a imprimir comanda» salía cortado (hz:9a3fa1e1:D4).
            .heightIn(min = with(LocalDensity.current) { MaterialTheme.typography.bodyMedium.lineHeight.toDp() } + AvoqadoTheme.spacing.lg * 2)
            .padding(horizontal = AvoqadoTheme.spacing.md),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
        if (!enabled && blockedByConnection) {
            // El mesero aprende el símbolo en un turno y deja de intentarlo.
            Icon(
                imageVector = Icons.Filled.CloudOff,
                contentDescription = "Necesita internet",
                tint = contentColor,
                modifier = Modifier.size(14.dp),
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = contentColor,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        }
    }
}

// MARK: - Importe personalizado

@Composable
private fun CustomAmountDialog(
    onDismiss: () -> Unit,
    onConfirm: (String, Int) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var amountText by remember { mutableStateOf("") }
    val cents = amountText.toDoubleOrNull()?.aCentavos() ?: 0

    AvoqadoDialog(
        title = "Importe personalizado",
        description = "Se agrega al tiempo seleccionado y se envía a la cuenta con la ronda.",
        onDismiss = onDismiss,
        actionButton = {
            PrimaryButton(
                text = "Agregar",
                onClick = { onConfirm(name, cents) },
                enabled = cents > 0,
                fullWidth = true,
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md)) {
            LabeledPillField(
                label = "Concepto (opcional)",
                value = name,
                onValueChange = { name = it },
                placeholder = "Ej. descorche",
            )
            LabeledPillField(
                label = "Monto (pesos)",
                value = amountText,
                onValueChange = { input -> amountText = input.filter { it.isDigit() || it == '.' } },
                placeholder = "0.00",
                keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal,
            )
        }
    }
}


// MARK: - Mover cuenta a otra mesa

@Composable
private fun MoveTableDialog(
    tables: List<com.avoqado.pos.tables.data.DiningTable>,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var selectedId by remember { mutableStateOf<String?>(null) }
    AvoqadoDialog(
        title = "Mover cuenta",
        description = if (tables.isEmpty()) {
            "No hay mesas libres a dónde mover la cuenta."
        } else {
            "La cuenta completa (productos y tiempos) se mueve a la mesa que elijas."
        },
        onDismiss = onDismiss,
        actionButton = {
            PrimaryButton(
                text = "Mover",
                onClick = { selectedId?.let(onConfirm) },
                enabled = selectedId != null,
                fullWidth = true,
            )
        },
    ) {
            if (tables.isNotEmpty()) {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    tables.forEach { table ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { selectedId = table.id }
                                .padding(vertical = AvoqadoTheme.spacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            androidx.compose.material3.RadioButton(
                                selected = selectedId == table.id,
                                onClick = { selectedId = table.id },
                            )
                            Text(
                                etiquetaDeMesa(table.number) + (table.areaName?.let { " · $it" } ?: ""),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }
    }
}


// MARK: - Pestaña Cliente (Square: buscador + adjuntar cliente al cheque)

@Composable
internal fun TableClientePanel(
    customerName: String?,
    porSubir: Boolean,
    onPickCustomer: () -> Unit,
    onDetachCustomer: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(AvoqadoTheme.spacing.md),
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
    ) {
        if (!porSubir && customerName.isNullOrBlank()) {
            Text(
                text = "Sin cliente asignado a la cuenta.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                    .padding(AvoqadoTheme.spacing.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    // Por sincronizar también se quita: si no, sin internet no hay cómo deshacer una elección por error (hz:2eb4740a:D14).
                    if (!porSubir) Text(customerName.orEmpty(), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (porSubir) "Cambio de cliente por sincronizar" else "Cliente de la cuenta",
                        style = if (porSubir) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = onDetachCustomer) { Text("Quitar", color = Color(0xFFD32F2F)) }
            }
        }
        ActionPill(
            label = if (customerName.isNullOrBlank()) "Asignar cliente" else "Cambiar cliente",
            enabled = true,
            onClick = onPickCustomer,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

// MARK: - Cortesía en la cuenta (toda)

@Composable
internal fun WholeCortesiaDialog(
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val reasons = listOf(
        "Error de entrada",
        "El cliente cambió de parecer",
        "Reclamo del cliente",
        "Amigos y familia",
        "Descuento de empleado",
        "Especial del administrador",
    )
    var selected by remember { mutableStateOf<String?>(null) }
    AvoqadoDialog(
        title = "Cortesía en la cuenta",
        description = "TODOS los productos se quedan en la cuenta pero dejan de cobrarse.",
        onDismiss = onDismiss,
        // Regala la cuenta entera: no se sale por un toque al vacío.
        dismissOnClickOutside = false,
        actionButton = {
            PrimaryButton(
                text = "Dar de cortesía",
                onClick = { selected?.let(onConfirm) },
                enabled = selected != null,
                fullWidth = true,
                destructive = true,
            )
        },
    ) {
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            Text("Motivo", fontWeight = FontWeight.SemiBold)
            reasons.forEach { reason ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { selected = reason }
                        .padding(vertical = AvoqadoTheme.spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    androidx.compose.material3.RadioButton(selected = selected == reason, onClick = { selected = reason })
                    Text(reason, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

// MARK: - Nombre y notas de la cuenta

/**
 * hz:15ec4b14:D25: se guarda sólo lo que el MESERO cambió contra lo que vio al abrir. Mandar las dos siempre borraba la nota que otra caja puso
 * mientras ésta corregía el nombre.
 */
@Composable
private fun NombreYNotas(viewModel: TableOrderViewModel, nombreActual: String, cerrar: () -> Unit) {
    val (nombreAlAbrir, notaAlAbrir) = remember { nombreActual to viewModel.notaDeLaCuenta() }
    NameNotesDialog(initialName = nombreAlAbrir, initialNotes = notaAlAbrir, onDismiss = cerrar) { name, notes ->
        cerrar()
        val nombre = name.takeIf { it.trim() != nombreAlAbrir.trim() }
        val nota = notes.takeIf { notaParaCocina(it) != notaParaCocina(notaAlAbrir) }
        if (nombre != null || nota != null) viewModel.updateDetails(name = nombre, notes = nota)
    }
}

@Composable
private fun NameNotesDialog(
    initialName: String,
    initialNotes: String,
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit,
) {
    var name by remember { mutableStateOf(initialName) }
    var notes by remember { mutableStateOf(initialNotes) }
    AvoqadoDialog(
        title = "Nombre y notas",
        onDismiss = onDismiss,
        actionButton = {
            PrimaryButton(
                text = "Guardar",
                onClick = { onConfirm(name, notes) },
                fullWidth = true,
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md)) {
            // Rótulo FUERA del campo: el placeholder de la píldora desaparece en
            // cuanto hay texto, y con la cuenta ya nombrada no había forma de
            // saber cuál campo era cuál. El `label` de Material sí flotaba.
            LabeledPillField(
                label = "Nombre de la cuenta",
                value = name,
                onValueChange = { name = it },
                placeholder = "Ej. Mesa de Juan",
            )
            LabeledPillField(
                label = "Notas (alergias, ocasión...)",
                value = notes,
                onValueChange = { notes = it },
                placeholder = "Ej. sin cebolla",
            )
            // Antes nadie más la leía: quien apuntaba aquí algo para sí tiene que saberlo.
            Text(
                text = "La cocina la lee en cada comanda de esta cuenta.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LabeledPillField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    keyboardType: androidx.compose.ui.text.input.KeyboardType = androidx.compose.ui.text.input.KeyboardType.Text,
) {
    Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xxs)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        AvoqadoPillTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = placeholder,
            keyboardType = keyboardType,
        )
    }
}

// MARK: - Conteo de clientes (comensales)

@Composable
private fun CoversDialog(
    initial: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var covers by remember { mutableStateOf(initial.coerceAtLeast(1)) }
    AvoqadoDialog(
        title = "Conteo de clientes",
        onDismiss = onDismiss,
        actionButton = {
            PrimaryButton(
                text = "Guardar",
                onClick = { onConfirm(covers) },
                fullWidth = true,
            )
        },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Comensales", modifier = Modifier.weight(1f))
            androidx.compose.material3.IconButton(onClick = { if (covers > 1) covers-- }) {
                Icon(Icons.Filled.Remove, contentDescription = "Menos")
            }
            Text(
                text = "$covers",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.sm),
            )
            androidx.compose.material3.IconButton(onClick = { if (covers < 200) covers++ }) {
                Icon(Icons.Filled.Add, contentDescription = "Más")
            }
        }
    }
}

// MARK: - Ventana de Descuentos de la cuenta (fuera de `TableOrderScreen`, que ya no cabe en un método de la JVM)

/** hz:9520ac8a:D2: la ventana «Descuentos» de la cuenta y los motivos que pide; sus estados viven aquí. */
@Composable
internal fun DescuentosDeLaCuenta(
    viewModel: TableOrderViewModel,
    catalogViewModel: CartViewModel,
    aplicados: List<com.avoqado.pos.tables.data.AppliedOrderDiscount>,
    alCerrar: () -> Unit,
) {
    // f998c8: el descuento de la mesa que espera su motivo (id y si pide aprobación).
    // hz:a3cf9914:D15: y los renglones que se veían al TOCAR «Aplicar»: detrás del diálogo la cuenta se sigue refrescando.
    var descuentoDeMesaEsperandoMotivo by remember { mutableStateOf<Triple<String, Boolean, List<String>>?>(null) }
    // 7133e3: el descuento manual de la mesa que espera su motivo.
    var descuentoManualEsperandoMotivo by remember { mutableStateOf<DescuentoManualPendiente?>(null) }
    run {
        val allDiscounts by catalogViewModel.discountsRepository.discounts.collectAsState()
        val aplicandoCupon by viewModel.aplicandoCupon.collectAsState()
        // hz:3f9045b4:D2: al abrir se vuelve a pedir la lista (un cupón puesto en pleno turno ya no sale).
        LaunchedEffect(Unit) { catalogViewModel.discountsRepository.fetchDiscounts(enFondo = true) }
        val botonEnCurso by viewModel.botonEnCurso.collectAsState()
        val botonesQuitados by viewModel.botonesQuitados.collectAsState()
        val descuentosEnLaCola by viewModel.descuentosEnLaCola.collectAsState()
        val cuenta by viewModel.check.collectAsState()
        var ahora by rememberAhoraDelNegocio(catalogViewModel::ahoraDelNegocio)
        // hz:3f9045b4:D2: los de cupón no se ofrecen (el SERVIDOR también los rechaza por su id en línea).
        val deCuenta = allDiscounts.filter { it.scope == "ORDER" && it.seOfreceEnCaja }
        // hz:2eb4740a:D2: los que van en camino no dicen su horario. La lista se vuelve a armar al saberse qué hay en la cola, y no en cada toque.
        val enCamino = descuentosEnLaCola?.values.orEmpty().toSet() + setOfNotNull(botonEnCurso)
        OrderDiscountsDialog(
            enCurso = botonEnCurso,
            enLaCola = descuentosEnLaCola?.values?.toSet(),
            quitados = botonesQuitados,
            available = remember(deCuenta, descuentosEnLaCola == null) { deCuenta.paraOfrecer(ahora, enCamino) },
            configurados = deCuenta.size,
            fueraDeHora = { if (it.id in enCamino) null else it.vigencia(ahora).razon },
            applied = aplicados,
            renglones = cuenta?.items.orEmpty(),
            seVeQuitar = viewModel.seVeQuitarDescuento(),
            // D4: el que pide la aprobación de un gerente no se encola sin red y abre el PIN si hace falta.
            // f998c8: con «Pedir motivo», primero el motivo (sirve sin red: la lista está guardada en el aparato).
            onApply = { id ->
                val elegido = allDiscounts.firstOrNull { it.id == id }
                ahora = catalogViewModel.ahoraDelNegocio()
                // Su hora terminó con la ventana abierta: la fila ya lo dice.
                if (elegido != null && elegido.vigencia(ahora) != VigenciaDelDescuento.Disponible) return@OrderDiscountsDialog
                val pide = elegido?.pideAprobacion == true
                if (viewModel.motivosDeDescuento.sePide) descuentoDeMesaEsperandoMotivo = Triple(id, pide, viewModel.renglonesALaVista())
                else viewModel.applyDiscount(id, pideAprobacion = pide)
            },
            onRemove = { id -> viewModel.removeDiscount(id) },
            onDismiss = alCerrar,
            // 7133e3: con «Pedir motivo», primero el motivo (como el del catálogo y como MOSTRADOR).
            onManual = { name, value, isPercentage ->
                val manual = DescuentoManualPendiente(if (isPercentage) "PERCENTAGE" else "FIXED_AMOUNT", value, name)
                if (viewModel.motivosDeDescuento.sePide) descuentoManualEsperandoMotivo = manual
                else viewModel.applyManualDiscount(manual.type, manual.value, manual.name)
            },
            onCoupon = { codigo -> viewModel.applyCoupon(codigo) },
            aplicandoCupon = aplicandoCupon,
        )
    }
    descuentoManualEsperandoMotivo?.let { manual ->
        com.avoqado.pos.pos.presentation.components.DialogoMotivoDeDescuento(
            motivos = viewModel.motivosDeDescuento.lista,
            titulo = "Motivo del descuento",
            detalle = listOf(manual.name.trim().ifBlank { "Descuento manual" }),
            textoConfirmar = "Aplicar descuento",
            onConfirmar = { motivo ->
                viewModel.applyManualDiscount(manual.type, manual.value, manual.name, motivo)
                descuentoManualEsperandoMotivo = null
            },
            onCancelar = { descuentoManualEsperandoMotivo = null },
        )
    }
    descuentoDeMesaEsperandoMotivo?.let { (id, pide, vistos) ->
        val allDiscounts by catalogViewModel.discountsRepository.discounts.collectAsState()
        com.avoqado.pos.pos.presentation.components.DialogoMotivoDeDescuento(
            motivos = viewModel.motivosDeDescuento.lista,
            titulo = "Motivo del descuento",
            detalle = listOfNotNull(allDiscounts.firstOrNull { it.id == id }?.name),
            textoConfirmar = "Aplicar descuento",
            onConfirmar = { motivo ->
                viewModel.applyDiscount(id, pideAprobacion = pide, motivo = motivo, loQueVe = vistos)
                descuentoDeMesaEsperandoMotivo = null
            },
            onCancelar = { descuentoDeMesaEsperandoMotivo = null },
        )
    }
}

// MARK: - Descuentos de orden en el cheque

/** 7133e3: el descuento manual que tecleó la caja, mientras elige su motivo. */
private data class DescuentoManualPendiente(val type: String, val value: Double, val name: String)

@Composable
internal fun OrderDiscountsDialog(
    available: List<com.avoqado.pos.pos.data.model.Discount>,
    /** hz:2eb4740a:D2: cuántos hay, con los que ya terminaron y no salen en [available]. */
    configurados: Int,
    /** hz:2eb4740a:D2: por qué no toca ahora, o null. */
    fueraDeHora: (com.avoqado.pos.pos.data.model.Discount) -> String?,
    applied: List<com.avoqado.pos.tables.data.AppliedOrderDiscount>,
    /** hz:3d4be3d8:D3: los productos de la cuenta: con dos «Hora feliz», cada fila dice de cuál es. */
    renglones: List<OrderDetailItem>,
    seVeQuitar: Boolean,
    enCurso: String?,
    /** hz:a3cf9914:D15: los que ya se dieron sin internet y esperan en la cola: se dice y no se vuelven a tocar (null = sin leerla todavía). */
    enLaCola: Set<String>?,
    quitados: Set<String>,
    onApply: (String) -> Unit,
    onRemove: (String) -> Unit,
    onDismiss: () -> Unit,
    /** 7133e3: «Descuento manual» (% o $), como en MOSTRADOR. Recibe nombre, valor y si es %. */
    onManual: (name: String, value: Double, isPercentage: Boolean) -> Unit = { _, _, _ -> },
    /** hz:9520ac8a:D2: el código del cupón que dio la clienta (el descuento con cupón ya no sale en «Disponibles»). */
    onCoupon: (codigo: String) -> Unit = {},
    /** Codex r2 #5: el cupón anterior todavía se está validando (red lenta): «Validando cupón…» y sin mandar otro. */
    aplicandoCupon: Boolean = false,
) {
    var conManual by remember { mutableStateOf(false) }
    var conCupon by remember { mutableStateOf(false) }
    var codigoDelCupon by remember { mutableStateOf("") }
    AvoqadoDialog(
        title = "Descuentos",
        onDismiss = onDismiss,
        actionButton = {
            PrimaryButton(
                text = "Listo",
                onClick = onDismiss,
                fullWidth = true,
            )
        },
    ) {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                if (applied.isNotEmpty()) {
                    Text("Aplicados", fontWeight = FontWeight.SemiBold)
                    if (seVeQuitar && applied.any { quitarDeLaRebaja(it).quitarActivo }) {
                        Text(NOTA_AL_QUITAR, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    applied.forEach { d ->
                        // D15: la rebaja fija del cobro de vales enseña «Quitar» en gris con su nota; tocar la fila dice por qué.
                        val quitar = quitarDeLaRebaja(d)
                        var conRazon by remember(d.id) { mutableStateOf(false) }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(if (quitar.razon != null) Modifier.clickable(onClickLabel = "Ver por qué está fija") { conRazon = !conRazon } else Modifier)
                                .padding(vertical = AvoqadoTheme.spacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(d.name, style = MaterialTheme.typography.bodyMedium)
                                renglones.firstOrNull { it.id == d.itemId }?.let {
                                    Text((if (it.quantity > 1) "${it.quantity}× " else "") + (it.productName ?: "Producto"), style = MaterialTheme.typography.bodySmall)
                                    LoQueLoDistingue(it)
                                }
                                Text(
                                    "-" + centsDisplay(kotlin.math.round(d.amount * 100).toInt()),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Success,
                                )
                                quitar.nota?.let {
                                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (conRazon) {
                                    quitar.razon?.let {
                                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                            val libre = quitar.quitarActivo && enCurso == null && d.id !in quitados
                            if (seVeQuitar) TextButton(onClick = { onRemove(d.id) }, enabled = libre) {
                                Text(
                                    when {
                                        enCurso == d.id -> "Quitando…"
                                        d.id in quitados -> "Quitado"
                                        else -> "Quitar"
                                    },
                                    color = if (libre) Color(0xFFD32F2F) else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                }
                // 7133e3 (hz:0555ee15:D2): el descuento a mano de la cuenta, con el MISMO formulario de MOSTRADOR.
                OutlinedButton(
                    onClick = { conManual = !conManual },
                    // Codex r4 #1: mientras un cupón se valida no sale otro descuento.
                    enabled = !aplicandoCupon,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
                ) {
                    Text("Descuento manual")
                }
                if (conManual) {
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                    com.avoqado.pos.pos.presentation.checkout.ManualDiscountEntry(
                        onApply = { name, value, isPercentage ->
                            onManual(name, value, isPercentage)
                            conManual = false
                        },
                    )
                }
                // hz:9520ac8a:D2: el cupón se da con su código, como en «Cupones» de Cobrar (Square y Toast lo piden también).
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                OutlinedButton(
                    onClick = { conCupon = !conCupon },
                    enabled = !aplicandoCupon,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
                ) {
                    Text(if (aplicandoCupon) "Validando cupón…" else "Cupón")
                }
                if (conCupon) {
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                    com.avoqado.pos.designsystem.components.AvoqadoPillTextField(
                        value = codigoDelCupon,
                        // El código se manda en mayúsculas (repositorio); aquí NO se transforma: con el autocompletado se comía letras.
                        onValueChange = { codigoDelCupon = it },
                        placeholder = "Código del cupón",
                        capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.Characters,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                    PrimaryButton(
                        text = "Aplicar cupón",
                        // Se cierra al tocar: un segundo toque no manda el mismo cupón otra vez.
                        onClick = {
                            onCoupon(codigoDelCupon)
                            codigoDelCupon = ""
                            conCupon = false
                        },
                        enabled = codigoDelCupon.isNotBlank(),
                        fullWidth = true,
                    )
                }
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                Text("Disponibles", fontWeight = FontWeight.SemiBold)
                // hz:39c8d06e:D2: lo que ya está arriba en «Aplicados» no se vuelve a ofrecer (como en «Cobros por servicio»).
                val disponibles = descuentosSinAplicar(available, applied, quitados)
                if (disponibles.isEmpty()) {
                    Text(
                        when {
                            configurados == 0 -> "No hay descuentos de orden configurados."
                            available.size < configurados -> NINGUN_DESCUENTO_AHORA
                            else -> "Todos los descuentos ya están en la cuenta."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                disponibles.forEach { d ->
                    val (texto, suelto) = com.avoqado.pos.tables.domain.botonDelDescuento(d.id, enLaCola, enCurso, aplicandoCupon)
                    // Fuera de su hora sale en gris y el SERVIDOR no lo rechaza (28-dic): docs/decisiones-de-producto/precedentes.md
                    val razon = fueraDeHora(d)
                    val libre = suelto && razon == null
                    val gris = Modifier.alpha(if (razon != null) 0.5f else 1f) // la razón no: se tiene que leer
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = libre) { onApply(d.id) }
                            .padding(vertical = AvoqadoTheme.spacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(d.name, style = MaterialTheme.typography.bodyMedium, modifier = gris)
                            Text(
                                // D14 (hz:a3cf9914:D14): una cortesía dice «toda la cuenta», no su `value` guardado como pesos.
                                d.valorEnDisponibles,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = gris,
                            )
                            // D4: se dice antes de tocarlo, no hasta que salga el teclado.
                            if (razon != null || d.pideAprobacion) {
                                Text(
                                    razon ?: "Pide la aprobación de un gerente",
                                    style = MaterialTheme.typography.bodySmall,
                                    // Sobre el gris de esta ventana, `onSurfaceVariant` no llega a 4.5:1.
                                    color = if (razon != null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Text(
                            texto,
                            color = if (libre) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
    }
}


// MARK: - Fusionar cuentas (el inverso de dividir)

@Composable
private fun MergeOrdersDialog(
    otras: List<Pair<com.avoqado.pos.tables.data.DiningTable, com.avoqado.pos.tables.data.OpenCheckSummary>>,
    onDismiss: () -> Unit,
    /** La cuenta elegida y la mesa o ficha donde se mostró (Ola 5, r9 #2). */
    onPick: (String, String) -> Unit,
) {
    AvoqadoDialog(
        title = "Fusionar cuentas",
        description = "Los productos de la cuenta que elijas se pasan a ESTA cuenta y aquella se cierra. Útil cuando dos mesas se juntan.",
        onDismiss = onDismiss,
    ) {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                if (otras.isEmpty()) {
                    Text(
                        "No hay otras cuentas abiertas.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                otras.forEach { (mesa, cuenta) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPick(cuenta.id, mesa.id) }
                            .padding(vertical = AvoqadoTheme.spacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = cuenta.name?.takeIf { it.isNotBlank() } ?: "Cuenta ${cuenta.orderNumber.takeLast(4)}",
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = (if (mesa.isTabSlot) mesa.number else etiquetaDeMesa(mesa.number)) + " · ${com.avoqado.pos.core.util.Plurales.articulos(cuenta.itemCount)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(textoCuentaEnPlano(cuenta), fontWeight = FontWeight.SemiBold)
                    }
                }
            }
    }
}

// MARK: - Dividir la cuenta (los 3 modos de Square)

@Composable
internal fun SplitModesDialog(
    seatsWithItems: Int,
    /** hz:14c40593:D4: por qué no se puede repartir en cuentas nuevas (por puesto o por producto); null = se puede. */
    motivoParaNoSeparar: String?,
    onDismiss: () -> Unit,
    onPorPuesto: () -> Unit,
    onPorArticulo: () -> Unit,
    onPartesIguales: () -> Unit,
) {
    AvoqadoDialog(
        title = "Dividir la cuenta",
        onDismiss = onDismiss,
    ) {
            Column {
                // Por puesto: usa los asientos ya asignados a cada línea.
                val puedePorPuesto = seatsWithItems >= 2 && motivoParaNoSeparar == null
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = puedePorPuesto, onClick = onPorPuesto)
                        .padding(vertical = AvoqadoTheme.spacing.sm),
                ) {
                    Text(
                        "Por puesto",
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (puedePorPuesto) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = if (seatsWithItems < 2) "Asigna asientos a los productos para usar esta opción"
                        else motivoParaNoSeparar ?: "Una cuenta por asiento ($seatsWithItems asientos con productos)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = motivoParaNoSeparar == null, onClick = onPorArticulo)
                        .padding(vertical = AvoqadoTheme.spacing.sm),
                ) {
                    Text(
                        "Por producto",
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (motivoParaNoSeparar == null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        motivoParaNoSeparar ?: "Eliges qué productos se van a una cuenta nueva",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onPartesIguales)
                        .padding(vertical = AvoqadoTheme.spacing.sm),
                ) {
                    Text("En partes iguales", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Parte el IMPORTE al cobrar, sin crear cuentas nuevas",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
    }
}

// MARK: - Menús por horario

@Composable
private fun MenusDialog(
    menus: List<com.avoqado.pos.tables.data.VenueMenu>,
    selectedMenuId: String?,
    todosEsActual: Boolean,
    onDismiss: () -> Unit,
    onPick: (String?) -> Unit,
) {
    AvoqadoDialog(
        title = "Menús",
        description = "Cambia qué productos muestra la cuadrícula. El menú con horario se elige solo según la hora de la sucursal.",
        onDismiss = onDismiss,
        actionButton = {
            PrimaryButton(text = "Listo", onClick = onDismiss, fullWidth = true)
        },
    ) {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                // Sin filtro: el catálogo completo, como antes de los menús.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onPick(null) }
                        .padding(vertical = AvoqadoTheme.spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Todos los productos",
                        fontWeight = if (todosEsActual) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier.weight(1f),
                    )
                    if (todosEsActual) {
                        Text("Actual", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }

                menus.forEach { menu ->
                    val esActual = menu.id == selectedMenuId
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPick(menu.id) }
                            .padding(vertical = AvoqadoTheme.spacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(menu.name, fontWeight = if (esActual) FontWeight.Bold else FontWeight.Normal)
                            val sub = buildList {
                                menu.scheduleDisplay?.let { add(it) }
                                if (menu.appliesNow) add("aplica ahora")
                                add("${menu.categoryIds.size} categorías")
                            }
                            Text(
                                text = sub.joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (esActual) {
                            Text("Actual", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
    }
}

// MARK: - Cobros por servicio (SUMAN al total: ingreso gravable)

@Composable
private fun ServiceChargesDialog(
    options: List<com.avoqado.pos.tables.data.ServiceChargeOption>,
    applied: List<com.avoqado.pos.tables.data.AppliedServiceCharge>,
    porSincronizar: List<com.avoqado.pos.tables.data.ServiceChargeOption>,
    leidos: Boolean?,
    enCurso: String?,
    quitados: Set<String>,
    onDismiss: () -> Unit,
    onApply: (String) -> Unit,
    onRemove: (String) -> Unit,
    onQuitarPorSincronizar: (String) -> Unit,
) {
    AvoqadoDialog(
        title = "Cobros por servicio",
        onDismiss = onDismiss,
        actionButton = {
            PrimaryButton(text = "Listo", onClick = onDismiss, fullWidth = true)
        },
    ) {
            val appliedIds = applied.mapNotNull { it.serviceChargeId }.toSet()
            // Al subir, la cuenta ya lo trae aplicado y la cola todavía puede nombrarlo un instante.
            val esperando = porSincronizar.filter { it.id !in appliedIds }
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                if (applied.isNotEmpty() || esperando.isNotEmpty()) {
                    Text("Aplicados", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    applied.forEach { a ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = AvoqadoTheme.spacing.sm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(a.name)
                                Text(
                                    text = "+" + money(a.amount) + if (a.isAutomatic) " · automático" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            // Un cargo automático se retira solo al corregir los
                            // comensales; quitarlo a mano volvería a aparecer.
                            if (!a.isAutomatic) {
                                val libre = enCurso == null && a.id !in quitados
                                TextButton(onClick = { onRemove(a.id) }, enabled = libre) {
                                    Text(
                                        when {
                                            enCurso == a.id -> "Quitando…"
                                            a.id in quitados -> "Quitado"
                                            else -> "Quitar"
                                        },
                                        color = if (libre) MaterialTheme.colorScheme.error else Color.Unspecified,
                                    )
                                }
                            }
                        }
                    }
                    esperando.forEach { cobro ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = AvoqadoTheme.spacing.sm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(cobro.name)
                                Text(
                                    text = cobro.valueDisplay + " · Por sincronizar",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TextButton(onClick = { onQuitarPorSincronizar(cobro.id) }, enabled = enCurso == null) {
                                // Su propia marca: con la de «Aplicar» decía «Quitando…» lo que se acababa de poner.
                                Text(if (enCurso == QUITAR_POR_SINCRONIZAR + cobro.id) "Quitando…" else "Quitar",
                                    color = if (enCurso == null) MaterialTheme.colorScheme.error else Color.Unspecified)
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                }

                val disponibles = options.filter { op -> op.id !in appliedIds && esperando.none { it.id == op.id } }
                Text("Disponibles", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (disponibles.isEmpty()) {
                    Text(
                        textoSinCobrosPorServicio(hayLista = options.isNotEmpty(), leidos),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                disponibles.forEach { op ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = AvoqadoTheme.spacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(op.name)
                            Text(
                                text = op.valueDisplay + (op.autoApplyMinCovers?.let { " · automático desde $it comensales" } ?: ""),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(onClick = { onApply(op.id) }, enabled = enCurso == null) {
                            Text(if (enCurso == op.id) "Aplicando…" else "Aplicar")
                        }
                    }
                }
            }
    }
}

/** hz:28d26371:D2: «No hay más» sólo si se sabe: sin red y sin lista guardada mandaba al MESERO a configurar lo que ya existe. PURA. */
internal fun textoSinCobrosPorServicio(hayLista: Boolean, leidos: Boolean?): String = when {
    hayLista || leidos == true -> "No hay más cobros configurados para esta sucursal."
    leidos == null -> "Cargando…"
    else -> "No se pudieron cargar los cobros por servicio. Vuelve a abrir esta ventana cuando haya conexión."
}

private fun money(v: Double): String = formatMoney(v)

// MARK: - Ordenar carrito (Square's sort cart)

@Composable
private fun SortCartDialog(
    onDismiss: () -> Unit,
    onPick: (TableOrderViewModel.CartSort) -> Unit,
) {
    AvoqadoDialog(
        title = "Ordenar carrito",
        description = "Reordena los productos sin enviar. Lo que ya está en cocina no cambia.",
        onDismiss = onDismiss,
    ) {
        Column {
            TableOrderViewModel.CartSort.entries.forEach { mode ->
                Text(
                    text = mode.label,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onPick(mode) }
                        .padding(vertical = AvoqadoTheme.spacing.sm),
                )
            }
        }
    }
}

// MARK: - Calculadora (Square's calculator — local, no toca la cuenta)

@Composable
private fun CalculatorDialog(onDismiss: () -> Unit) {
    var display by remember { mutableStateOf("0") }
    var accumulator by remember { mutableStateOf<Double?>(null) }
    var pendingOp by remember { mutableStateOf<String?>(null) }
    var freshEntry by remember { mutableStateOf(true) }

    fun currentValue(): Double = display.replace(",", ".").toDoubleOrNull() ?: 0.0

    fun showNumber(v: Double) {
        display = if (v == v.toLong().toDouble()) v.toLong().toString()
        else String.format(java.util.Locale.US, "%.2f", v)
    }

    fun applyPending() {
        val acc = accumulator
        val op = pendingOp
        if (acc == null || op == null) {
            accumulator = currentValue()
            return
        }
        val rhs = currentValue()
        val result = when (op) {
            "+" -> acc + rhs
            "−" -> acc - rhs
            "×" -> acc * rhs
            "÷" -> if (rhs == 0.0) 0.0 else acc / rhs
            else -> rhs
        }
        accumulator = result
        showNumber(result)
    }

    fun digit(d: String) {
        display = if (freshEntry || display == "0") d else display + d
        freshEntry = false
    }

    fun operator(op: String) {
        applyPending()
        pendingOp = op
        freshEntry = true
    }

    val keys = listOf(
        listOf("7", "8", "9", "÷"),
        listOf("4", "5", "6", "×"),
        listOf("1", "2", "3", "−"),
        listOf("0", ".", "=", "+"),
    )

    AvoqadoDialog(
        title = "Calculadora",
        onDismiss = onDismiss,
        actionButton = {
            PrimaryButton(
                text = "Limpiar",
                onClick = {
                    display = "0"; accumulator = null; pendingOp = null; freshEntry = true
                },
                fullWidth = true,
            )
        },
    ) {
            Column {
                Text(
                    text = display,
                    style = MaterialTheme.typography.displaySmall,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.End,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = AvoqadoTheme.spacing.md),
                )
                keys.forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                        row.forEach { key ->
                            TextButton(
                                onClick = {
                                    when (key) {
                                        "=" -> {
                                            applyPending()
                                            pendingOp = null
                                            freshEntry = true
                                        }
                                        "+", "−", "×", "÷" -> operator(key)
                                        "." -> if (!display.contains(".")) {
                                            display = if (freshEntry) "0." else "$display."
                                            freshEntry = false
                                        }
                                        else -> digit(key)
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(key, style = MaterialTheme.typography.titleMedium)
                            }
                        }
                    }
                }
            }
    }
}

// MARK: - Separar en otra cuenta (Square's separate checks)

/**
 * hz:a9657299:D1: la ventana «Peso» de Cobrar, para la primera pieza de la fila. `key` por apertura: la siguiente (aunque sea del mismo
 * producto) empieza vacía. Como se abre en el mismo lugar y con la pieza anterior quizá todavía en el plato (auditoría r1), dice qué pieza
 * es, no hace caso a un toque doble y no ofrece el peso que se acaba de agregar.
 */
@Composable
internal fun VentanaDePeso(
    pieza: TableOrderViewModel.PiezaPorPesar,
    isTablet: Boolean,
    scaleState: com.avoqado.pos.scale.ScaleConnectionState,
    onRetryScale: () -> Unit,
    onAdd: (apertura: Long, kg: Double) -> Unit,
    onDismiss: (apertura: Long) -> Unit,
    automatico: com.avoqado.pos.pos.data.model.AutomaticoDelRenglon? = null,
) = androidx.compose.runtime.key(pieza.captura.apertura) {
    val apertura = pieza.captura.apertura
    var atiende by remember { mutableStateOf(pieza.numero == 1) }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(ESPERA_ENTRE_PESADAS_MS)
        atiende = true
    }
    val plato = remember { com.avoqado.pos.scale.PlatoPorCambiar(pieza.kgYaAgregados) }
    val bascula = plato.filtra(scaleState)
    val faltaCambiarla = bascula != scaleState
    val cerrar = { if (atiende) onDismiss(apertura) }
    com.avoqado.pos.pos.presentation.product.WeightCapturePanel(
        product = pieza.captura.product,
        isTablet = isTablet,
        scaleState = bascula,
        avisoDeEtiqueta = if (pieza.de == 1) null
            else "Pieza ${pieza.numero} de ${pieza.de}" + if (faltaCambiarla) ": cambia la pieza de la báscula" else "",
        atiende = atiende,
        onRetryScale = onRetryScale,
        onAdd = { kg -> onAdd(apertura, kg) },
        onDismiss = cerrar,
        automatico = automatico,
    )
}

private const val ESPERA_ENTRE_PESADAS_MS = 500L

/** «0.850 kg × $420.00/kg» bajo el nombre, como en el carrito de Cobrar. Nada en lo que no es por kilo. */
@Composable
private fun ResumenDePeso(resumen: String?) {
    resumen ?: return
    Text(
        text = resumen,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

private val OrderDetailItem.resumenDePeso: String?
    get() = weightQuantity?.let { com.avoqado.pos.pos.data.model.resumenDelPeso(it, unitPrice) }

/** Los extras del renglón, sin cortarlos nunca. */
@Composable
private fun ExtrasDelRenglon(item: OrderDetailItem) {
    if (item.modifiers.isEmpty()) return
    Text(
        text = juntarExtrasRepetidos(item.modifiers.map { etiquetaEnCocina(it.name, it.notes) }).map(::enUnRenglon).joinToString(", "), // D40
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** Donde se elige un renglón: con «$10 menos», dos dulces quedan con el mismo importe y sólo esto dice cuál es cuál (hz:2eb4740a:D14). */
@Composable
private fun LoQueLoDistingue(item: OrderDetailItem) {
    ResumenDePeso(item.resumenDePeso)
    ExtrasDelRenglon(item)
    item.seat?.let { Text("Asiento $it", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
}

/** hz:14c40593:D4: el ViewModel pasó a otra cuenta de la mesa. Se recoge una vez, también si pasó mientras la pantalla se volvía a armar. */
@Composable
private fun AlCambiarDeCuenta(viewModel: TableOrderViewModel, alCambiar: (CambioDeCuenta) -> Unit) {
    val cambio by viewModel.cambioDeCuenta.collectAsState()
    LaunchedEffect(cambio) { cambio?.let { if (viewModel.cambioDeCuenta.compareAndSet(it, null)) alCambiar(it) } }
    val laQueCambio by viewModel.noSePuedeDeshacer.collectAsState()
    if (laQueCambio != null) NoSePuedeDeshacerDialog(onCerrar = { viewModel.noSePuedeDeshacer.value = null }, onFusionar = viewModel::fusionarLaQueCambio)
}

@Composable
private fun NoSePuedeDeshacerDialog(onCerrar: () -> Unit, onFusionar: () -> Unit) = AvoqadoDialog(
    title = "No se puede deshacer",
    onDismiss = onCerrar,
    actionButton = {
        Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
            PrimaryButton(text = "Fusionar cuentas", onClick = onFusionar, fullWidth = true)
            TextButton(onClick = onCerrar, modifier = Modifier.fillMaxWidth()) { Text("Cerrar") }
        }
    },
) { Text(com.avoqado.pos.tables.domain.LA_CUENTA_CAMBIO_DESPUES, style = MaterialTheme.typography.bodyLarge) }

/**
 * H75: el carrito del cobro de la mesa, el MISMO mientras el cobro siga abierto. Su [nombre] («Mesa 4 - 2») es el de cuando se abrió: si otro
 * aparato cobra la primera cuenta, ésta pasa a llamarse «Mesa 4», y con otro carrito el cobro niega la tarjeta de regalo.
 */
@Composable
internal fun carritoDelCobro(semillaCents: Int, orderId: String?, descuentoCents: Int, nombre: String,
    armar: (String) -> com.avoqado.pos.pos.presentation.cart.CartState): com.avoqado.pos.pos.presentation.cart.CartState =
    remember(semillaCents, orderId, descuentoCents) { armar(nombre) }

/** «Separar en otra cuenta» con su espera: la hoja sigue abierta hasta que se abre el cobro y, si no se pudo, ahí mismo dice por qué. */
@Composable
private fun SepararEnOtraCuenta(viewModel: TableOrderViewModel, items: List<OrderDetailItem>, sinRed: Boolean, onCerrar: (separada: Boolean) -> Unit) {
    var separando by remember { mutableStateOf(false) }
    var motivo by remember { mutableStateOf<String?>(null) }
    // Mientras separa, detrás de la hoja ya se cambió a la cuenta nueva: la lista se queda en lo que se eligió.
    val alTocar = remember(separando) { items }
    val cargando by viewModel.isLoadingCheck.collectAsState()
    val enCola by viewModel.outboxPending.collectAsState()
    // H53: sin internet, el botón sólo promete cobrar si la cuenta nueva va a salir con su importe. Con internet se lee y se cobra.
    val seCobraAqui by produceState(true, items, sinRed, cargando, enCola, separando) { value = !sinRed || viewModel.loSeparadoSeCobraAqui() }
    SplitCheckDialog(
        items = if (separando) alTocar else items,
        onDismiss = { onCerrar(false) },
        onConfirm = { ids ->
            separando = true
            motivo = null
            viewModel.separarYCobrar(ids) { fallo ->
                separando = false
                motivo = fallo
                if (fallo == null) onCerrar(true)
            }
        },
        separando = separando,
        sinRed = sinRed,
        seCobraAqui = seCobraAqui,
        motivo = motivo,
    )
}

/** Lo elegido se recuerda por esta llave: lo «Por sincronizar» cambia de id al subir y no debe desmarcarse solo. */
private val OrderDetailItem.llaveDelRenglon: String
    get() = externalId?.takeIf(com.avoqado.pos.tables.data.RondaConLlave::esLlave) ?: id

@Composable
internal fun SplitCheckDialog(
    items: List<OrderDetailItem>,
    onDismiss: () -> Unit,
    onConfirm: (List<String>) -> Unit,
    separando: Boolean = false,
    sinRed: Boolean = false,
    seCobraAqui: Boolean = true,
    motivo: String? = null,
) {
    var marcados by remember { mutableStateOf(setOf<String>()) }
    // Sólo cuenta lo que sigue en la cuenta: otro aparato pudo llevarse o anular lo marcado.
    val elegidos = items.filter { it.llaveDelRenglon in marcados }
    // Lo que se va a cobrar sale de lo que mandó el SERVIDOR (ya con descuentos y servicio); si falta una parte, no se promete ninguno.
    val importe = elegidos.sumOf { it.parteCents ?: 0 }.takeIf { elegidos.isNotEmpty() && elegidos.all { it.parteCents != null } }
    val falta = when (elegidos.size) {
        0 -> "Elige los productos que quieres separar."
        items.size -> "Deja al menos un producto en la cuenta original."
        else -> null
    }
    // Un combo se va completo (el SERVIDOR no acepta medio): tocar una pieza marca o quita todas.
    fun alternar(item: OrderDetailItem) {
        val juntos = items.filter { it.id == item.id || it.orderPromotionId != null && it.orderPromotionId == item.orderPromotionId }
            .map { it.llaveDelRenglon }.toSet()
        marcados = if (item.llaveDelRenglon in marcados) marcados - juntos else marcados + juntos
    }
    AvoqadoDialog(
        title = "Separar en otra cuenta",
        description = "Elige lo que se va a una cuenta nueva de esta mesa. Debe quedar al menos un producto.".takeIf { !separando },
        onDismiss = { if (!separando) onDismiss() },
        actionButton = {
            Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                motivo?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                if (!separando) listOfNotNull(
                    falta ?: "Con descuentos y servicio incluidos.".takeIf { importe != null && seCobraAqui },
                    if (!seCobraAqui) "Falta confirmar el importe: se separa ahora y se cobra cuando vuelva la conexión."
                    else "Sin internet: se cobra en efectivo y se sube sola al volver la conexión.".takeIf { sinRed },
                ).forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                PrimaryButton(
                    text = when {
                        separando -> "Separando…"
                        !seCobraAqui -> "Separar"
                        falta == null && importe != null -> "Separar y cobrar ${centsDisplay(importe)}"
                        else -> "Separar y cobrar"
                    },
                    onClick = { onConfirm(elegidos.map { it.id }) },
                    enabled = falta == null && !separando,
                    fullWidth = true,
                )
            }
        },
    ) {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                items.forEach { item ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !separando) { alternar(item) }
                            .padding(vertical = AvoqadoTheme.spacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        androidx.compose.material3.Checkbox(
                            checked = item.llaveDelRenglon in marcados,
                            onCheckedChange = { alternar(item) },
                            enabled = !separando,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text("${item.quantity}× ${item.productName ?: "Producto"}", style = MaterialTheme.typography.bodyMedium)
                            LoQueLoDistingue(item)
                        }
                        Text(centsDisplay(item.parteCents ?: kotlin.math.round(item.total * 100).toInt()))
                    }
                }
            }
    }
}

/** El número entre paréntesis cuenta sólo lo que el importe de al lado incluye: el borrador y las rondas sin sincronizar
 *  tienen su propia tarjeta; mezclarlos daba «Subtotal (2) $0.00» (QA de la 2.24, 14-oct). */
internal fun articulosEnElSubtotal(check: OrderDetail?): Int = check?.items.orEmpty().sumOf { it.quantity }

internal fun textoSubtotalDeMesa(check:OrderDetail?):String {
    if(check==null || check.importePorConfirmar) return "Por confirmar"
    val cents=check.let {
        val sub=kotlin.math.round(it.subtotal*100).toInt()
        // Sin sus cobros por servicio: con sólo un descorche decía «Subtotal (0) $50.00» (hz:28d26371:D2).
        if(sub>0) sub else kotlin.math.round((it.total-it.serviceChargeAmount)*100).toInt()
    }
    return centsDisplay(cents)
}
internal fun motivoPreCuentaEnPanel(hasSent:Boolean,motivoCuenta:String?):String? =
    motivoCuenta ?: if(hasSent) null else "Todavía no hay nada enviado a cocina, así que no hay cuenta que imprimir."

/** Una fila del resumen de la cuenta: etiqueta a la izquierda, importe a la derecha. */
@Composable
private fun FilaDeSaldo(etiqueta: String, valor: String, fuerte: Boolean = false, color: Color = Color.Unspecified) {
    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xs))
    Row(modifier = Modifier.fillMaxWidth().padding(horizontal = AvoqadoTheme.spacing.xs)) {
        val estilo = if (fuerte) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium
        val peso = if (fuerte) FontWeight.SemiBold else null
        Text(text = etiqueta, style = estilo, fontWeight = peso, color = color, modifier = Modifier.weight(1f))
        Text(text = valor, style = estilo, fontWeight = peso, color = color)
    }
}
