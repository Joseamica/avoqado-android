package com.avoqado.pos.pos.presentation.checkout

import com.avoqado.pos.designsystem.components.ruedaDeLado
import com.avoqado.pos.giftcards.data.avisoTrasElAbono
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import com.avoqado.pos.core.domain.PlanTier
import kotlinx.serialization.encodeToString
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CardGiftcard
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.repeatOnLifecycle
import com.avoqado.pos.loyalty.data.avisoDelPremio
import com.avoqado.pos.loyalty.data.comoPremioPorAplicar
import com.avoqado.pos.loyalty.data.queFaltaAlPremio
import com.avoqado.pos.loyalty.data.tituloDelPremio
import com.avoqado.pos.areatickets.presentation.AreaTicketOperationsState
import com.avoqado.pos.areatickets.presentation.AreaTicketOperationsViewModel
import com.avoqado.pos.areatickets.presentation.textoDeValesSinPapel
import com.avoqado.pos.areatickets.presentation.valePendienteDeImpresionMessage
import com.avoqado.pos.core.util.formatMoney

import com.avoqado.pos.customers.presentation.CreateCustomerView
import com.avoqado.pos.customers.presentation.CustomersView
import com.avoqado.pos.customers.domain.esTextoDeTelefono
import com.avoqado.pos.customers.presentation.CustomersViewModel
import com.avoqado.pos.designsystem.components.anilloDeFoco
import com.avoqado.pos.designsystem.components.AtajoDeTeclado
import com.avoqado.pos.designsystem.components.BarreraDeAtajos
import com.avoqado.pos.designsystem.components.HojaConAtajo
import com.avoqado.pos.designsystem.components.CantidadTecleable
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.TeclaDeAtajo
import com.avoqado.pos.designsystem.components.AvoqadoPillTextField
import com.avoqado.pos.designsystem.components.AvoqadoSuccessToast
import com.avoqado.pos.designsystem.components.AvoqadoWarningToast
import com.avoqado.pos.designsystem.components.sinTeclasDetrasDelCobro
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.payment.presentation.PaymentFlowScreen
import com.avoqado.pos.payment.presentation.SplitConfig
import com.avoqado.pos.payment.presentation.SplitPaymentSheet
import com.avoqado.pos.printing.data.PDF_DEL_VALE_DISPONIBLE
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.Promotion
import com.avoqado.pos.pos.presentation.cart.AutomaticoEnElDetalle
import com.avoqado.pos.pos.presentation.cart.precioSobreSuRebaja
import com.avoqado.pos.pos.presentation.cart.CartPanelView
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import com.avoqado.pos.pos.presentation.cart.TipoDeLaVenta
import com.avoqado.pos.pos.presentation.cart.ResultadoPagarDespues
import com.avoqado.pos.pos.presentation.cart.ScannedBarcodeResult
import com.avoqado.pos.pos.presentation.cart.StaffSelectorSheet
import com.avoqado.pos.pos.presentation.cart.quedarCon
import com.avoqado.pos.pos.presentation.product.CreateProductView
import com.avoqado.pos.pos.presentation.product.NoteSubView
import com.avoqado.pos.pos.presentation.product.ProductDetailPanel
import com.avoqado.pos.pos.presentation.product.ProductGridView
import com.avoqado.pos.pos.presentation.product.WeightCapturePanel
import com.avoqado.pos.pos.presentation.product.productoDeLaFicha
import com.avoqado.pos.pos.presentation.promotions.PromotionSheet
import com.avoqado.pos.pos.presentation.promotions.PromotionsPanel
import com.avoqado.pos.pos.presentation.promotions.PromotionsPanelViewModel
import com.avoqado.pos.pos.presentation.promotions.pestanasVisibles
import com.avoqado.pos.pos.presentation.promotions.resolverModoPanel
import com.avoqado.pos.tpvsettings.data.PanelMode
import com.avoqado.pos.pos.presentation.scanner.BarcodeScannerView
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.designsystem.components.CapaDelCobro
import com.avoqado.pos.designsystem.components.hayCapaEncima
import com.avoqado.pos.designsystem.components.panelEncima
import com.avoqado.pos.designsystem.components.sinElegirseConTab
import com.avoqado.pos.designsystem.components.tiraEncima
import com.avoqado.pos.pos.presentation.search.SearchOverlayView
import com.avoqado.pos.scale.ScaleCaptureViewModel
import com.avoqado.pos.tables.presentation.PastillaDelProducto
import com.avoqado.pos.tables.presentation.giroSinComida
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class InputTab(val label: String) {
    KEYPAD("Teclado"),
    SHORTCUTS("Atajos"),
    PRODUCTS("Todos los productos"),
    /**
     * Promociones. 🔴 Sólo aparece cuando el modo resuelto del panel es `TAB`:
     * con el panel lateral el cajero tendría DOS entradas a lo mismo, y con
     * `HIDDEN` el local lo apagó a propósito. Ver `resolverModoPanel`.
     */
    PROMOS("Promociones"),
    MOSAIC("Configurar"),
}

private enum class CustomerSelectionContext {
    GENERAL,
    PAY_LATER,
}

/**
 * 🔴 DINERO (hz:f240839f:D18). Regresa al piso la mesa que se quedó cobrándose: al llegar a «Cobrar» y mientras está al frente. Al irse no: esta
 * pantalla convive ~700 ms con «Mesas», y si ahí ya tocaron «Pagar» le quitaba la cuenta a ese cobro (los $30 entraron como venta suelta).
 * [mesa] es la sesión entera (hz:f240839f:D15): si algo de ella cambia justo al soltarla, `estacionar` se niega y hay que volver a intentarlo.
 */
@Composable
internal fun SoltarLaMesaPegada(mesa: Any?, soltar: () -> Unit) {
    val alSoltar by rememberUpdatedState(soltar)
    LaunchedEffect(Unit) { alSoltar() }
    val ciclo = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(ciclo, mesa) { ciclo.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) { alSoltar() } }
}

@Composable
fun CheckoutScreen(
    isTablet: Boolean,
    roleManager: RoleManager? = null,
    cartViewModel: CartViewModel = hiltViewModel(),
    onResultadoDeTarjetas: (String) -> Unit = {},
    onOpenReservation: (String) -> Unit = {},
) {
    val creditsViewModel: com.avoqado.pos.customers.presentation.CustomerCreditsViewModel = hiltViewModel()
    // Las membresías del catálogo salen sólo a quien puede leerlas Y venderlas: venderla en el carrito cobra y después llama al
    // mismo `credit-packs/:packId/sell` (`creditPacks:sell`); sin él se cobraba y la entrega quedaba por revisar (hz:1c2e2347:D2).
    val vendeMembresias = roleManager?.let { it.canReadCreditPacks && it.canVenderPaquetes } == true
    // Membresías cobradas que NO se entregaron: dinero adentro sin su
    // contraparte. Se avisa aquí, en el mostrador, no sólo en el log.
    val membresiasSinEntregar by creditsViewModel.undeliveredGrants.collectAsState()
    val entregaSoloEsperaRed by creditsViewModel.entregaSoloEsperaRed.collectAsState()
    val cartState by cartViewModel.cartState.collectAsState()
    val sucursal by cartViewModel.sucursal.collectAsState(initial = null)
    val tarjetasViewModel: com.avoqado.pos.giftcards.presentation.TarjetasDeRegaloViewModel = hiltViewModel()
    val hojaDeTarjetas by tarjetasViewModel.hoja.collectAsState()
    val prendiendoTarjetas by tarjetasViewModel.prendiendo.collectAsState()
    val errorAlPrenderTarjetas by tarjetasViewModel.errorAlPrender.collectAsState()
    val tarjetasPrendidas by tarjetasViewModel.prendidas.collectAsState()
    var mostrarHojaDeTarjetas by remember { mutableStateOf(false) }
    var consultaDeTarjeta by remember { mutableStateOf<Pair<String, com.avoqado.pos.giftcards.data.PruebaDeTarjeta?>?>(null) }
    var aperturaDeTarjetas by rememberSaveable { mutableStateOf<String?>(null) }
    val ventaDeTarjetas = aperturaDeTarjetas?.let { raw -> runCatching {
        kotlinx.serialization.json.Json.decodeFromString<Triple<String, com.avoqado.pos.giftcards.data.AjustesDeTarjetas, String>>(raw)
    }.getOrNull() }
    var cuentaDeTarjetasCancelada by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(cartState.isEmpty) { tarjetasViewModel.alAbrir(cartState.isEmpty) }
    LaunchedEffect(hojaDeTarjetas.mosaicoVisible) {
        if (!hojaDeTarjetas.mosaicoVisible) {
            mostrarHojaDeTarjetas = false
            consultaDeTarjeta = null
        }
    }
    val abrirTarjetas: (() -> Unit)? = if (hojaDeTarjetas.mosaicoVisible) ({
        tarjetasViewModel.alAbrir(cartViewModel.cartState.value.isEmpty)
        mostrarHojaDeTarjetas = true
    }) else null
    val isLoading by cartViewModel.isLoading.collectAsState()
    val staffOptions by cartViewModel.staffOptions.collectAsState()
    val isStaffLoading by cartViewModel.isStaffLoading.collectAsState()
    val staffError by cartViewModel.staffError.collectAsState()
    val referralCodeState by cartViewModel.referralCode.collectAsState()
    val referralUiState by cartViewModel.referralValidation.collectAsState()
    val areaTicketOperations: AreaTicketOperationsViewModel = hiltViewModel()
    val areaOperationsState by areaTicketOperations.state.collectAsState()
    // D12 (Codex r2 #5): el ViewModel sobrevive a la navegación y su `init` no vuelve a correr; al volver a la
    // pantalla se reintentan los registros de impresión de vales que salieron sin poder avisarse a Avoqado.
    LifecycleResumeEffect(Unit) {
        areaTicketOperations.retryPendingPrintRecords()
        areaTicketOperations.revisarValesSinPapel()
        onPauseOrDispose { }
    }
    // Regla 10 (vales, r7): la venta con abono que el carrito no trae, para el aviso fijo «Cobrar saldo».
    val saldoDeVales by cartViewModel.saldoDeVales.collectAsState()
    val tarjetasEnLectura by cartViewModel.tarjetasEnLectura.collectAsState()
    // D8: cualquier lectura pendiente, también la de una venta vaciada a media lectura: es lo que hace esperar a «Cobrar»
    // (`hayConsultasDeCodigo`), y sin el aviso el toque no haría nada en silencio (Codex r5 #4 sobre r4 #2).
    val buscandoCliente = tarjetasEnLectura.isNotEmpty()
    // hz:6855eadb:D1: un cobro con saldo de este aparato sigue sin respuesta (tras «Lo reviso después» el carrito quedó vacío).
    val recuperacionDeSaldo: com.avoqado.pos.giftcards.presentation.RecuperacionDeSaldoViewModel = hiltViewModel()
    val solicitudesDeTarjeta by recuperacionDeSaldo.solicitudes.collectAsState()
    // hz:655766e6:D1: y si a esta sesión el SERVIDOR no la deja revisarlo (403), la franja dice a quién pedírselo.
    val saldoSinPermiso by recuperacionDeSaldo.sinPermiso.collectAsState()
    val sesionDeSaldo = recuperacionDeSaldo.sesion?.collectAsState()?.value
    val saldoSinConfirmar = remember(solicitudesDeTarjeta, recuperacionDeSaldo.venue, saldoSinPermiso, sesionDeSaldo) {
        com.avoqado.pos.giftcards.presentation.avisoDeSaldoSinConfirmar(solicitudesDeTarjeta, recuperacionDeSaldo.venue,
            sinPermiso = recuperacionDeSaldo.sinPermisoParaRevisar(solicitudesDeTarjeta))
    }
    val scaleCaptureViewModel: ScaleCaptureViewModel = hiltViewModel()
    val scaleState by scaleCaptureViewModel.state.collectAsState()

    // Al llegar y otra vez al entrar alguien: con tu PROPIO PIN desde las iniciales de la barra esta pantalla ni se deja ni se rehace, y
    // «Vendiendo» se quedaba en quien estaba elegido.
    val sesion by cartViewModel.generacionDeSesion.collectAsState()
    LaunchedEffect(sesion) { cartViewModel.venderComoLaSesion() }
    // hz:0dc01bdd:D3: en una tienda, una estética o un consultorio, elegir el tipo antes de agregar nada, o por producto, sólo estorba.
    val vendeComida = remember(sesion) { !giroSinComida(cartViewModel.giro) }

    // Walk-in class flow: if a class was just reserved on the class screen,
    // drop it into the cart on arrival (Square-style: service enters the sale).
    LaunchedEffect(Unit) {
        cartViewModel.consumePendingClassSeed()
        cartViewModel.restoreAreaTicketSession()
    }

    // Mantener viva la sesión de cobro mientras haya vales en el carrito.
    // iOS ya lo hacía (`maintainAreaTicketCheckout`) y Android tenía el método
    // en el repositorio SIN un solo llamador: la sesión moría a los 30 minutos
    // aunque el cajero estuviera trabajando en ella, y el error salía al cobrar.
    val hasAreaTicketLines = cartState.items.any { it.locked }
    val latidoPedido by cartViewModel.latidoPedido.collectAsState()
    LaunchedEffect(hasAreaTicketLines, latidoPedido) {
        if (!hasAreaTicketLines) return@LaunchedEffect
        val ttl = areaOperationsState.settings?.areaTickets?.claimTtlSeconds ?: 120
        val intervalMs = (ttl / 2).coerceIn(15, 60) * 1_000L
        while (true) {
            // Un bache de red no debe sacar al cajero del cobro: el siguiente
            // latido reintenta y materializar sigue exigiendo servidor.
            runCatching { cartViewModel.heartbeatAreaTicketSession() }
            kotlinx.coroutines.delay(intervalMs)
        }
    }

    // TABLE_SERVICE (PRO) — table ORDERING lives on the dedicated
    // TableOrderScreen now; the register only keeps the PAYING seam: the
    // session seeds the cart with the check total so the NORMAL payment flow
    // (tips, terminal, split) charges the EXISTING table order. With no
    // session active everything below is inert.
    val tablesViewModel: com.avoqado.pos.tables.presentation.TablesViewModel = hiltViewModel()
    // La MISMA instancia que monta `PaymentFlowScreen` más abajo (mismo owner de navegación):
    // es lo que permite que el aviso de comanda sobreviva a cerrar el cobro. Ver el bloque de
    // «LA COMANDA QUE NO SALIÓ» al final de esta pantalla.
    val paymentFlowViewModel: com.avoqado.pos.payment.presentation.PaymentFlowViewModel = hiltViewModel()
    val tableSessionActive by tablesViewModel.tableSession.active.collectAsState()

    // Upsell "¿Algo más?" — el momento previo al cobro. Con la perilla apagada o
    // sin reglas, todo esto es inerte y el cobro no se entera de que existe.
    val upsellViewModel: com.avoqado.pos.pos.presentation.upsell.UpsellViewModel = hiltViewModel()
    val upsellMoment by upsellViewModel.moment.collectAsState()
    // Aquí nunca se cobra una mesa: se cobran en su pantalla (`TableOrderScreen`). Preguntar en cada paso «¿hay una mesa cobrándose?» le
    // quitaba su cuenta a la venta de aquí cuando la mesa de antes seguía pegada (hz:f240839f:D15). La que llega así regresa al piso:
    // `consumePendingTableCobrar`.
    val upsellContext = com.avoqado.pos.pos.presentation.upsell.UpsellContext.COUNTER

    // Promociones (PRO) — combos, paquetes y 2x1 a la vista del cajero. Dónde se
    // pinta lo decide el ajuste del local corregido por el ancho REAL de la
    // superficie (ver `resolverModoPanel`); `HIDDEN` lo apaga y es lo único que
    // puede hacerlo desaparecer, porque lo eligió el propio dueño.
    val promotionsViewModel: PromotionsPanelViewModel = hiltViewModel()
    val promociones by promotionsViewModel.promociones.collectAsState()
    val estadoPromociones by promotionsViewModel.estado.collectAsState()
    val comboCourses by promotionsViewModel.serviceCourses.collectAsState()
    val comboCourseNotice by promotionsViewModel.courseNotice.collectAsState()
    val ajustePanelPromos by promotionsViewModel.ajustePanelCajero.collectAsState()
    // Al entrar y con cada ⟳ (o un aviso de precio cambiado): una promoción retirada en el panel ya no se queda a la venta (hz:afea9bc6:D11),
    // ni una sugerencia de «¿Algo más?» (D12). Entre tanto, cada 5 min lo hace solo `RefrescoDelCatalogo`.
    val recargasDelCatalogo by cartViewModel.recargasDelCatalogo.collectAsState()
    LaunchedEffect(recargasDelCatalogo) { promotionsViewModel.refresh(); upsellViewModel.refresh() }
    // Extras de cada pieza de un combo: sólo con un SERVIDOR que los entiende (si no, null = se vende como hoy).
    val gruposDeLaPieza: (com.avoqado.pos.pos.data.model.PromotionOption) -> List<com.avoqado.pos.pos.data.model.ProductModifierGroup>? = { opcion ->
        com.avoqado.pos.pos.presentation.promotions.gruposDeLaPieza(opcion, cartViewModel.products.value, promociones.componentModifiers)
    }
    // 🔴 `remember`, no lectura directa: `puedeAplicar` desemboca en
    // `venuePermissions`, que descifra EncryptedSharedPreferences y decodifica
    // JSON. Leerlo en cada recomposición de la pantalla más caliente de la app es
    // caro y no aporta nada.
    // La llave incluye `estadoPromociones` a propósito: ese estado se mueve en
    // CADA ciclo de refresco —incluido el que dispara un cambio de local—, así
    // que un upgrade de plan o un cambio de permisos a media sesión se recogen en
    // el siguiente refresco en vez de quedarse congelados hasta reiniciar la app.
    // (El juez sigue siendo el server al aplicar; esto sólo decide qué se pinta.)
    // Y la revisión de la foto del plan (planes libres B3, Codex b3 r2 #2): «Cobrar» se queda abierta todo el turno y las promociones
    // sólo se recargan al entrar; sin ella, una oferta nueva seguía nombrando el plan viejo hasta reiniciar.
    val revisionDelPlan = promotionsViewModel.revisionDelPlan
    val promosPlanPermitido = remember(promociones, estadoPromociones, revisionDelPlan) {
        promotionsViewModel.planPermitido
    }
    val promosPlanRequerido = remember(promociones, estadoPromociones, revisionDelPlan) { promotionsViewModel.planRequerido }
    val promosTierRequerido = remember(promociones, estadoPromociones, revisionDelPlan) { promotionsViewModel.tierRequerido }
    val promosPuedeAplicar = remember(promociones, estadoPromociones, revisionDelPlan) {
        promotionsViewModel.puedeAplicar
    }
    // Al tocar una promoción: si algún grupo tiene más de una opción se abre la
    // hoja para elegir; si no, entra directo al carrito. La lógica vive en
    // `PromotionSheet.kt` y en `CartViewModel`, no aquí.
    var promocionEnEleccion by remember { mutableStateOf<Promotion?>(null) }
    var promocionAgregada by remember { mutableStateOf<String?>(null) }
    var promocionNoAgregada by remember { mutableStateOf<String?>(null) }
    // Se celebra SÓLO si de verdad entró (`aplicarPromocion` devuelve false
    // cuando falta elegir un grupo): un "¡Combo agregado!" que miente es peor
    // que no celebrar.
    val agregarPromocion: (Promotion, Map<String, String>, Map<String, List<com.avoqado.pos.pos.data.model.SelectedModifier>>) -> Unit = { promo, selecciones, extras ->
        if (cartViewModel.aplicarPromocion(
                promo, selecciones,
                extras = extras,
                piezasConExtras = com.avoqado.pos.pos.presentation.promotions.piezasConExtras(promo, selecciones, gruposDeLaPieza),
            )
        ) {
            promocionAgregada = promo.name
        } else {
            // Un toque que no hace NADA es peor que un error: pasa cuando la
            // promoción llega sin opciones que resolver (dato incompleto del
            // catálogo), y el cajero se queda picando la tarjeta.
            promocionNoAgregada = promo.name
        }
    }
    val onPromotionTap: (Promotion) -> Unit = { promo ->
        if (promo.requiereEleccion || promotionsViewModel.usesServiceCourses ||
            com.avoqado.pos.pos.presentation.promotions.comboPideExtras(promo, gruposDeLaPieza)
        ) promocionEnEleccion = promo else agregarPromocion(promo, emptyMap(), emptyMap())
    }
    // Quitar una línea de promoción quita el combo COMPLETO — se avisa antes.
    // El `CartViewModel` lo garantiza igual venga de donde venga el borrado;
    // esto es el aviso, no la regla.
    var promocionAQuitar by remember { mutableStateOf<CartItem?>(null) }
    // Un producto de un vale abre su ventana: quitar sólo ése, dejar menos piezas o quitar el vale completo (hz:310453f8:D2).
    var renglonDeValeAbierto by remember { mutableStateOf<String?>(null) }
    val cambiandoVales by cartViewModel.cambiandoVales.collectAsState()
    val deshacerVales by cartViewModel.deshacerVales.collectAsState()
    val quitarLineaDelCarrito: (String) -> Unit = { itemId ->
        val linea = cartState.items.firstOrNull { it.id == itemId }
        val deVale = com.avoqado.pos.pos.presentation.cart.renglonDeVale(cartState.items, itemId)
        when {
            linea?.promotionInstanceId != null -> promocionAQuitar = linea
            deVale != null && !deVale.nadaQueElegir -> renglonDeValeAbierto = itemId
            else -> cartViewModel.quitarPorElCajero(itemId)
        }
    }
    SoltarLaMesaPegada(tableSessionActive) { cartViewModel.consumePendingTableCobrar() }
    // D13: el choque con otra reserva ya no tira la clase: queda en «Clase pendiente» (`ClasePendiente`).
    var selectedProduct by remember { mutableStateOf<Product?>(null) }
    var fichaAMedias by remember { mutableStateOf(false) }   // la nota, la cortesía o el motivo de esa ficha, a medio escribir
    // Venta por peso (báscula): producto por peso pendiente de capturar peso.
    // D7: cada apertura de la captura de peso lleva su número ([CapturaDePeso]).
    var capturaDePeso by remember { mutableStateOf<CapturaDePeso?>(null) }
    val aperturasDePeso = remember { java.util.concurrent.atomic.AtomicLong() }
    // Codex D7 r2 #3: volver a leer el producto que ya se está pesando no es otra apertura (no borra su peso tecleado).
    val abrirCapturaDePeso: (Product) -> Unit = { nuevo ->
        val abierta = capturaDePeso
        // Codex D7 r3 #3: el mismo producto toma su ficha vigente (su precio nuevo) sin cambiar de apertura, como develop.
        capturaDePeso = if (abierta?.product?.id == nuevo.id) abierta.copy(product = nuevo)
        else CapturaDePeso(nuevo, aperturasDePeso.incrementAndGet())
    }
    // Cómo se ve el mostrador en ESTE aparato: densidad de la cuadrícula y orden
    // de las pestañas. Es estado y no una lectura suelta porque la pestaña
    // "Configurar" lo cambia sin salir de la pantalla — el cajero tiene que ver
    // el efecto al instante, no al reabrir la app.
    val layoutCtx = androidx.compose.ui.platform.LocalContext.current
    var tamanoTiles by remember { mutableStateOf(CheckoutLayoutPrefs.tileSize(layoutCtx)) }
    var ordenGuardado by remember { mutableStateOf(CheckoutLayoutPrefs.ordenGuardado(layoutCtx)) }
    val recargarLayout: () -> Unit = {
        tamanoTiles = CheckoutLayoutPrefs.tileSize(layoutCtx)
        ordenGuardado = CheckoutLayoutPrefs.ordenGuardado(layoutCtx)
    }
    // Abre en la PRIMERA pestaña del orden del aparato, no en el teclado a fuerza:
    // un local que vende por producto no arranca tecleando importes.
    var selectedTab by remember {
        mutableStateOf(ordenarPestanas(ordenGuardado, InputTab.entries).first())
    }
    var showSearch by remember { mutableStateOf(false) }
    // «Buscar» de Cobrar abre vacío, con F3 o con la barra (hz:310453f8:D1). Se limpia aquí y no en `SearchOverlayView`: ese
    // buscador también es el de Mesas, donde en tableta el texto se conserva a propósito (hz:cc708532:D3).
    val abrirBuscador = { cartViewModel.updateSearchQuery(""); showSearch = true }
    val cursorDeBuscar = remember { FocusRequester() }
    // «Menú del aparato»: sólo la CUADRÍCULA se filtra (búsqueda, pistola y atajos leen todo). `verTodo` vive en la pantalla,
    // sobrevive a la búsqueda y se apaga al cambiar de aparato/negocio.
    val filtroDelAparato: com.avoqado.pos.pos.presentation.product.FiltroDelAparatoViewModel = hiltViewModel()
    val visiblesDelAparato by filtroDelAparato.visibleCategoryIds.collectAsState()
    val aparatoId by filtroDelAparato.terminalId.collectAsState()
    var verTodo by remember { mutableStateOf(false) }
    LaunchedEffect(aparatoId) { verTodo = false }
    val productosDelCatalogo by cartViewModel.enVenta.collectAsState()
    val categoriasConProductos = remember(productosDelCatalogo) {
        productosDelCatalogo.mapNotNullTo(HashSet()) { it.categoryId ?: it.category?.id }
    }
    val categoriasDeLaCuadricula = com.avoqado.pos.pos.presentation.product.MenuDelAparato
        .filtroDeCobrar(visiblesDelAparato, verTodo, categoriasConProductos)
    // Fase 2 (hz:ca384958:D3): «Agregar {producto}» por cada parte que falta según el SERVIDOR (con la disponibilidad de la cuadrícula),
    // «Usar sin …», «Reintentar» y «Cobrar sin el premio».
    val cotizandoHuella by cartViewModel.cotizandoHuella.collectAsState()
    val accionesDelCombo: (com.avoqado.pos.pos.presentation.cart.CartState) -> com.avoqado.pos.pos.presentation.cart.AccionesDelCombo? = { carrito ->
        if (!carrito.premioEsCombo) null else com.avoqado.pos.pos.presentation.cart.AccionesDelCombo(
            productosParaAgregar = carrito.partesQueFaltan
                .mapNotNull { cartViewModel.productoParaAgregar(it, categoriasDeLaCuadricula) }.distinctBy { it.id },
            onAgregar = { producto -> handleProductTap(producto, cartViewModel, { selectedProduct = it }, abrirCapturaDePeso) },
            prepararUsarSin = cartViewModel::prepararUsarSin,
            usarSin = { cartViewModel.usarSinLoQueFalta(it) },
            calculando = cotizandoHuella != null && cotizandoHuella == carrito.huellaDeLaCotizacion,
            reintentar = cartViewModel::reintentarCotizacion,
            cobrarSinElPremio = { cartViewModel.setPendingStampReward(null) },
        )
    }
    var amountCents by remember { mutableIntStateOf(0) }
    DisposableEffect(amountCents > 0) {
        com.avoqado.pos.bloqueo.PantallaDelPos.importeTecleado.value = amountCents > 0
        onDispose { com.avoqado.pos.bloqueo.PantallaDelPos.importeTecleado.value = false }
    }
    // `rememberSaveable`: con `remember` a secas, cambiar de pestaña desmontaba el flujo de
    // cobro y la pantalla "Cobro sin confirmar" desaparecía sin dejar rastro. La llave del
    // cobro vive en disco (ver SecureStorage.pendingCardChargesJson), pero además la
    // pantalla debe seguir ahí al volver.
    var showPaymentFlow by rememberSaveable { mutableStateOf(false) }
    var tarjetaPreseleccionada by remember { mutableStateOf<com.avoqado.pos.giftcards.data.TarjetaIdentificada?>(null) }
    // La tarjeta elegida es de ESTA venta: tras «Vaciar», la siguiente no la hereda (hz:254955fc:D1).
    LaunchedEffect(cartState.identidadDeVenta) { tarjetaPreseleccionada = null }
    // hz:a5bfa5e4:D6 (Codex r1 #7): saveable, para que girar la tablet no pierda la cuenta con saldo ni lo que pidió la cajera.
    var cuentaConSaldoPendiente by rememberSaveable { mutableStateOf<String?>(null) }
    var cuentaConSaldoVisible by rememberSaveable { mutableStateOf<String?>(null) }
    var cuentaQueQuedoAbierta by rememberSaveable { mutableStateOf<String?>(null) }
    var saldoRegresado by rememberSaveable { mutableStateOf(false) }
    // hz:a5bfa5e4:D6 (plan B): del último abono con saldo, el `externalId` de su cuenta (para su comanda al quedar pagada) y lo que pagó.
    var externalIdDelAbono by rememberSaveable { mutableStateOf<String?>(null) }
    /** Codex r3 #8: la cuenta de ese `externalId`. Otra cuenta que se abra aquí (un rechazo de otra venta) no hereda su folio. */
    var ordenDelAbono by rememberSaveable { mutableStateOf<String?>(null) }
    var avisoDelAbono by rememberSaveable { mutableStateOf<String?>(null) }
    // Desenlace de un cobro que quedó pendiente de OTRA venta. Vive aquí —y no en el flujo
    // de pago— porque el mensaje tiene que sobrevivir al cierre de ese flujo.
    var previousChargeNotice by rememberSaveable { mutableStateOf<String?>(null) }
    var paymentCartSnapshot by remember { mutableStateOf<CartState?>(null) }
    var showNoteDialog by remember { mutableStateOf(false) }
    var currentNote by remember { mutableStateOf("") }
    var showIPhoneCart by remember { mutableStateOf(false) }
    var selectedCartItem by remember { mutableStateOf<CartItem?>(null) }
    val abrirRenglon: (CartItem) -> Unit = { item ->
        if (item.areaTicketId != null) renglonDeValeAbierto = item.id else selectedCartItem = item
    }
    // 🔴 El cliente de la venta vive en el CARRITO, no en un `remember` de aquí:
    // girar la tablet (o el modo oscuro al anochecer, o un cambio de idioma o de
    // tamaño de fuente) recrea la Activity, el carrito sobrevive y un `remember`
    // pelón volvía a null — la orden nacía SIN cliente y se perdían lealtad, CFDI
    // e historial de esa persona. Tercer caso del mismo patrón en esta pantalla,
    // después de `chargingAgainstOrderId` y `pendingPackGrant`. Ver
    // `CartViewModel.selectedCustomer`.
    val selectedCustomer by cartViewModel.selectedCustomer.collectAsState()
    // D2: el aviso del descuento del cliente (sin permiso, otro descuento, combo, tope o sin red).
    val avisoDescuentoDelCliente by cartViewModel.avisoDescuentoDelCliente.collectAsState()
    val accionDescuentoDelCliente: (com.avoqado.pos.pos.presentation.cart.AvisoDescuentoDelCliente.Accion) -> Unit = { accion ->
        when (accion) {
            com.avoqado.pos.pos.presentation.cart.AvisoDescuentoDelCliente.Accion.PEDIR_AUTORIZACION ->
                cartViewModel.pedirAutorizacionDelDescuento()
            com.avoqado.pos.pos.presentation.cart.AvisoDescuentoDelCliente.Accion.USAR_EL_DEL_CLIENTE ->
                cartViewModel.usarDescuentoDelCliente()
        }
    }
    // Los sellos del cliente de la venta, junto a su nombre: se lean como se haya elegido (lista, escáner o carrito guardado).
    val sellosViewModel: com.avoqado.pos.customers.presentation.CustomerStampsViewModel =
        hiltViewModel(key = "sellos-del-carrito")
    val estadoDeSellos by sellosViewModel.estado.collectAsState()
    val premiosDelCliente by sellosViewModel.premiosPorCobrar.collectAsState()
    val conexionParaSellos by cartViewModel.conexionConAvoqado.collectAsState(initial = true)
    val sellosDelCliente = com.avoqado.pos.customers.presentation.sellosEnElCarrito(estadoDeSellos)
    // Membresías: a credit-pack sale needs a customer; grant captured at charge time.
    var showPackCustomerRequired by remember { mutableStateOf(false) }
    var showPackNoSplitAlert by remember { mutableStateOf(false) }
    var showComboNoSplitAlert by remember { mutableStateOf(false) }
    var showClearCartConfirm by remember { mutableStateOf(false) }
    // Descuento de la CUENTA COMPLETA, abierto desde el carrito (founder,
    // 2026-09-01). El estado vive aquí y no en el carrito porque las dos
    // variantes —panel de tablet y hoja de teléfono— disparan la misma hoja.
    var showOrderDiscountSheet by remember { mutableStateOf(false) }
    // 🔴 DINERO. Las membresías capturadas viven en el CARRITO, no en un `remember`
    // de aquí: girar la tablet recrea la Activity, `showPaymentFlow` revive
    // (`rememberSaveable`) y un `remember` pelón volvía a null — se cobraban los
    // $500 y el cliente se quedaba sin una sola clase. Ver
    // `CartViewModel.pendingPackGrant`.
    var showCustomersSheet by remember { mutableStateOf(false) }
    var showCreateCustomer by remember { mutableStateOf(false) }
    // El alta que pidió el formulario abierto: misma persistencia que su bandera, y se borra al abrir otro (Codex apps r5).
    var altaDelFormulario by remember { mutableStateOf<Long?>(null) }
    var createCustomerSearchText by remember { mutableStateOf("") }
    var showSavedSnackbar by remember { mutableStateOf(false) }
    var savedCartError by remember { mutableStateOf<String?>(null) }
    /** hz:83064746:D5: el título del aviso cuando no es del carrito guardado (la venta en pantalla ya se cobró). */
    var tituloDelAviso by remember { mutableStateOf<String?>(null) }
    // f998c8: la última puerta del motivo (qué descuentos lo piden y qué sigue al elegirlo). Null = no hay ventana.
    var motivosPorPedir by remember { mutableStateOf<Pair<List<String>, () -> Unit>?>(null) }
    // f998c8: el ajuste de precio de un producto YA en el carrito espera su motivo (renglón y precio nuevo).
    var ajusteEsperandoMotivo by remember { mutableStateOf<Pair<String, Int>?>(null) }
    /** f998c8: si algo pide motivo y no lo trae, abre la ventana y devuelve true; al elegir, se pone y sigue [siguiente]. */
    fun faltaMotivo(siguiente: () -> Unit): Boolean {
        val faltan = cartViewModel.descuentosSinMotivo()
        if (faltan.isEmpty()) return false
        motivosPorPedir = faltan to siguiente
        return true
    }
    var showBarcodeScanner by remember { mutableStateOf(false) }
    var showCreateProduct by remember { mutableStateOf(false) }
    var createProductInitialName by remember { mutableStateOf("") }
    var createProductInitialGtin by remember { mutableStateOf("") }
    var unknownBarcode by remember { mutableStateOf<String?>(null) }
    var barcodeError by remember { mutableStateOf<String?>(null) }
    var tarjetaSinLeer by remember { mutableStateOf<com.avoqado.pos.loyalty.data.TarjetaSinLeer?>(null) }
    var codigoDoble by remember { mutableStateOf<String?>(null) }
    var areaTicketAddedCount by remember { mutableStateOf<Int?>(null) }
    // La tarjeta digital que el cajero acaba de escanear, si escaneó una.
    var scannedCustomerCard by remember { mutableStateOf<com.avoqado.pos.loyalty.data.WalletScanResponse?>(null) }
    // hz:797e1cc9:D2: el premio que la cajera tocó con la clienta elegida por nombre. Se lee ahora, para ESA clienta y ESA venta.
    var premioTocado by remember { mutableStateOf<PremioTocado?>(null) }
    val cancelacionesPendientes by paymentFlowViewModel.cancelacionesPendientes.collectAsState()
    val citaEnOtraCuenta by paymentFlowViewModel.citaEnOtraCuenta.collectAsState()
    // También con la conexión: al volver la red, «Sellos: sin conexión» no se queda pegado hasta cambiar de cliente.
    // D2: y con otra venta, al cerrar «Clientes» (pudo re-elegir a la misma), al salir del cobro y al terminar una cancelación de fondo:
    // un premio pudo ganarse, gastarse o volver. Con «Clientes» o el cobro encima no se lee: se lee al cerrarlos.
    LaunchedEffect(
        selectedCustomer?.id, conexionParaSellos, cartState.identidadDeVenta, showCustomersSheet, showPaymentFlow, cancelacionesPendientes.size,
    ) {
        if (showCustomersSheet || showPaymentFlow) return@LaunchedEffect
        selectedCustomer?.id?.let { sellosViewModel.cargar(it, enElCarrito = true) } ?: sellosViewModel.olvidarCliente()
    }
    // hz:0e9fdf20:D1: ¿trae un anticipo de su cita de hoy? Al volver de su cita la pantalla se vuelve a montar y pregunta otra vez; al cerrar
    // «Clientes» también, por lo mismo que los sellos.
    val anticiposViewModel: AnticipoDelClienteViewModel = hiltViewModel()
    LaunchedEffect(selectedCustomer?.id, conexionParaSellos, cartState.identidadDeVenta, showCustomersSheet, showPaymentFlow) {
        if (!showCustomersSheet && !showPaymentFlow) anticiposViewModel.preguntar(selectedCustomer?.id)
    }
    val anticiposDelCliente: @Composable () -> Unit = {
        // La cuenta de una venta a medias no hace falta: nunca es la de una cita con anticipo.
        AnticiposDelClienteRows(anticiposViewModel, cartState, emptySet(), onOpenReservation)
    }
    var showSplitPayment by rememberSaveable { mutableStateOf(false) }
    // "Dividir la cuenta" from the table panel: auto-open the split sheet once
    // on arrival (flag consumed so re-compositions don't re-open it).
    LaunchedEffect(tableSessionActive?.openSplitOnArrival) {
        tableSessionActive?.takeIf { it.openSplitOnArrival }?.let {
            tablesViewModel.tableSession.cambiar { it.copy(openSplitOnArrival = false) }
            showSplitPayment = true
        }
    }
    var showStaffSelector by remember { mutableStateOf(false) }
    var pendingSplitConfig by remember { mutableStateOf(SplitConfig()) }
    var customerSelectionContext by remember { mutableStateOf(CustomerSelectionContext.GENERAL) }
    var payLaterError by remember { mutableStateOf<String?>(null) }
    var payLaterAviso by remember { mutableStateOf<String?>(null) }
    // D39 (atajo «Usar puntos»): su ventana, su error y su desenlace.
    var showUsarPuntos by rememberSaveable { mutableStateOf(false) }
    var errorUsarPuntos by remember { mutableStateOf<String?>(null) }
    // Sin candado de plan en el aparato: si el plan no trae la lealtad, la ventana lo dice con la respuesta del SERVIDOR (Codex C1-r5 #2).
    val abrirUsarPuntos: (() -> Unit)? = {
        errorUsarPuntos = null
        showUsarPuntos = true
    }
    val resultadoUsarPuntos by cartViewModel.resultadoUsarPuntos.collectAsState()
    // D39 v3 «C»: la cuenta que dejó el atajo, abierta encima de Cobrar. Mientras está, Cobrar no recibe códigos ni teclas (Codex v3 #7).
    val cuentaDelAtajo by cartViewModel.cuentaDelAtajo.collectAsState()
    LaunchedEffect(resultadoUsarPuntos) {
        when (val r = resultadoUsarPuntos ?: return@LaunchedEffect) {
            // Creada: la cuenta se abre encima de Cobrar (`cuentaDelAtajo`, v3 «C»); aquí sólo se cierra esta ventana.
            com.avoqado.pos.pos.presentation.cart.ResultadoPagarDespues.Creada -> showUsarPuntos = false
            // Sin red o por otro importe: la venta ya salió como «Pagar después»; se dice en ámbar.
            is com.avoqado.pos.pos.presentation.cart.ResultadoPagarDespues.Aviso -> { showUsarPuntos = false; payLaterAviso = r.texto }
            is com.avoqado.pos.pos.presentation.cart.ResultadoPagarDespues.Error -> errorUsarPuntos = r.texto
        }
        cartViewModel.consumirResultadoUsarPuntos()
    }
    var showPayLaterSuccessToast by remember { mutableStateOf(false) }
    var reabrirPagarDespues by remember { mutableStateOf(false) }
    val checkoutScope = rememberCoroutineScope()
    // hz:83064746:D5: la consulta de «¿la tarjeta ya pagó esta venta?» antes de volver a cobrarla; null = no hay.
    var revisionDelCobroAnterior by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    /** hz:15ec4b14:D11: la tarjeta de esta venta que nadie sabe si pasó. */
    var tarjetaSinConfirmar by remember { mutableStateOf<String?>(null) }
    val revisionDeTarjetas by cartViewModel.revisionDeTarjetas.collectAsState()
    // La respuesta puede llegar con el aviso ya abierto: si pasó, lo dice; si consta que no, se quita y «Cobrar» ya abre.
    LaunchedEffect(revisionDeTarjetas) {
        if (tarjetaSinConfirmar == null) return@LaunchedEffect
        tarjetaSinConfirmar = cartViewModel.avisoDeTarjetaSinConfirmar()
        cartViewModel.avisoDeYaCobrado()?.let {
            tarjetaSinConfirmar = null
            tituloDelAviso = "Esta venta ya se cobró"
            savedCartError = it
        }
    }
    LaunchedEffect(tarjetaSinConfirmar != null) {
        if (tarjetaSinConfirmar == null) return@LaunchedEffect
        cartViewModel.seguirPreguntandoPorLaTarjeta()
        if (cartViewModel.cartState.value.valesVencidos != null) tarjetaSinConfirmar = null // ese aviso ya lo dice
    }
    val context = LocalContext.current
    val customersViewModel: CustomersViewModel = hiltViewModel()
    val pdfDocumentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf"),
    ) { uri ->
        val export = areaTicketOperations.state.value.pdfExport
        if (uri == null || export == null) {
            areaTicketOperations.cancelPendingPdfExport()
        } else {
            checkoutScope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri, "w")?.use { output ->
                            output.write(export.bytes)
                        } ?: error("No se pudo abrir el archivo seleccionado.")
                    }
                }
                result
                    .onSuccess {
                        areaTicketOperations.confirmPendingPdfSaved { ventaQueEmitio ->
                            // J7: sólo termina la venta que emitió el vale; otra venta en pantalla no se toca.
                            cartViewModel.finalizarVentaSiEs(ventaQueEmitio)
                        }
                    }
                    .onFailure { error ->
                        areaTicketOperations.failPendingPdfExport(
                            error.message ?: "No se pudo guardar el PDF.",
                        )
                    }
            }
        }
    }

    LaunchedEffect(areaOperationsState.pdfExport?.code) {
        areaOperationsState.pdfExport?.let { export ->
            runCatching { pdfDocumentLauncher.launch(export.fileName) }
                .onFailure { error ->
                    areaTicketOperations.failPendingPdfExport(
                        error.message ?: "Este dispositivo no tiene un selector de archivos disponible.",
                    )
                }
        }
    }

    // 🔴 Aquí vivía el espejo `LaunchedEffect(selectedCustomer?.id) {
    // setSelectedCustomer(...) }` que copiaba el `remember` de la pantalla hacia
    // el carrito. Se borró, y no sólo por redundante: al recrearse la Activity el
    // `remember` nacía en null y este efecto **borraba también la copia buena del
    // ViewModel** antes de que nadie la leyera. Con dos copias, la frágil ganaba.
    // Ahora hay una sola, la del carrito, y la pantalla sólo la lee.

    val openGeneralCustomerPicker: () -> Unit = {
        customerSelectionContext = CustomerSelectionContext.GENERAL
        showCustomersSheet = true
    }
    val openPayLaterCustomerPicker: () -> Unit = {
        customerSelectionContext = CustomerSelectionContext.PAY_LATER
        showCustomersSheet = true
    }
    fun confirmPayLaterOrder() {
        // Del FLUJO, no de la variable capturada por `collectAsState()`: es el
        // mismo criterio que `proceedToPayment` con el carrito — en la ruta que
        // manda un id al server se lee el valor de AHORA, no el de la última
        // recomposición.
        val customerId = cartViewModel.selectedCustomer.value?.id
        if (customerId.isNullOrBlank()) {
            openPayLaterCustomerPicker()
            return
        }
        // f998c8: «Pagar después» también crea la venta: un descuento sin motivo lo pide antes (también para la fila sin red).
        if (faltaMotivo { confirmPayLaterOrder() }) return
        // 27-oct (R7): el envío vive en el CARRITO, no en esta pantalla. La venta sale del carrito al mandarla y el
        // desenlace llega por `resultadoPagarDespues`, aunque la pantalla se recree.
        cartViewModel.pagarDespues(customerId)
    }

    val resultadoPagarDespues by cartViewModel.resultadoPagarDespues.collectAsState()
    LaunchedEffect(resultadoPagarDespues) {
        when (val resultado = resultadoPagarDespues ?: return@LaunchedEffect) {
            // La venta se fue a «pagar después» a nombre de este cliente: el carrito ya la soltó con su cliente.
            ResultadoPagarDespues.Creada -> {
                customerSelectionContext = CustomerSelectionContext.GENERAL
                showPayLaterSuccessToast = true
            }
            // Sin red, o creada por otro importe: la venta ya salió, y se dice en ámbar (nunca como error).
            is ResultadoPagarDespues.Aviso -> {
                customerSelectionContext = CustomerSelectionContext.GENERAL
                payLaterAviso = resultado.texto
            }
            is ResultadoPagarDespues.Error -> payLaterError = resultado.texto
        }
        cartViewModel.consumirResultadoPagarDespues()
    }

    /**
     * Congela el total y abre el cobro.
     *
     * 🔴 El carrito se lee del FLUJO (`cartViewModel.cartState.value`), NO de la
     * variable `cartState` capturada por `collectAsState()`. Si el upsell acaba de
     * meter un producto, esa variable todavía trae el carrito VIEJO hasta la
     * siguiente recomposición: se cobraría sin el producto aceptado y `clearCart()`
     * lo borraría después — el negocio regala el producto y la orden ni lo registra.
     */
    fun proceedToPayment(
        cart: CartState = cartViewModel.cartState.value,
        dudaRevisada: Boolean = false,
        /** «Cobrar de todas formas»: la cajera ya leyó que nadie sabe si la tarjeta pasó. Vale para este toque, no para el siguiente. */
        aunSinConfirmar: Boolean = false,
    ) {
        // D9: con el cobro ya abierto no se vuelve a fotografiar la venta (p. ej. «¿Algo más?» que sigue montado tras «Dividir»).
        if (cartViewModel.cobroAbierto) return
        // Ni con el cobro de otra cuenta encima: «Revisando el cobro anterior…» termina segundos después y lo abría debajo (hz:e2e4d9ec:D1).
        if (com.avoqado.pos.payment.domain.PaymentOverlayState.isPaying.value) return
        // hz:f240839f:D15: F12 puede entrar antes de que corra el efecto que suelta la mesa pegada; este cobro se la llevaría.
        cartViewModel.consumePendingTableCobrar()
        // Codex iOS r3 #1: mientras «Pagar después» manda esta venta, no se cobra (botón, F12, upsell, dividir).
        if (cartViewModel.detenerPorPagarDespues()) return
        // 🔴 D2 (spec punto 18): el descuento del cliente sin permiso ni PIN suficiente (carrito restaurado por otra sesión, cuenta que
        // creció tras el PIN) no llega al cobro: lo dice con el texto del 403. Todos los caminos al cobro pasan por aquí.
        // D9: si al descuento de cuenta le falta el PIN del gerente, se pide aquí; con él, el siguiente «Cobrar» ya sale.
        if (cartViewModel.detenerCobroPorDescuentoDelCliente()) return
        // Mientras se consulta un código leído, el cobro no se abre: lo leído entra ANTES de fotografiar el carrito, y un
        // vale no queda en la sesión de vales sin cobrarse. Lo cuenta el CARRITO, que sobrevive a que esta pantalla se
        // recree (pendientes, Codex r2 #1 a r4 #1). Es una fracción de segundo; el siguiente «Cobrar» ya abre. Todos los
        // caminos al cobro (botón, F12, upsell, dividir) pasan por aquí.
        if (cartViewModel.hayConsultasDeCodigo) return
        // f998c8: la última puerta del motivo. Un carrito restaurado, una venta que regresó del cobro con saldo o cualquier camino
        // que no preguntó: lo que pide motivo y no lo trae se pide aquí, antes de fotografiar el carrito. Mesas tiene su propio flujo.
        if (faltaMotivo { proceedToPayment() }) return
        cartViewModel.bloqueoDeEntrega()?.let { savedCartError = it; return }
        // D1 (26-oct): la primera parte de esta venta se guardó sin red; el resto se cobra en la MISMA venta cuando suba.
        if (cartViewModel.detenerCobroPorParteEnEspera()) return
        // Regla 11 (vales) y tablero D3 (venta normal): una venta a medio cobrar sólo se cobra por su saldo; el carrito dice
        // qué quitar. Antes lo agregado se cobraba como venta nueva llevándose el saldo de la vieja.
        if (cartViewModel.detenerCobroDeVentaCambiada()) return
        // 🔴 DINERO. Rumbo A (hz:ca384958:D3), A3b: un premio combo sin su importe del SERVIDOR no abre el cobro: el carrito lo cotiza
        // (una sola vez aunque toquen dos) y la cajera vuelve a tocar con el total nuevo. Va al final para cotizar la venta ya completa.
        if (cartViewModel.comboDetieneElCobro()) return
        // 🔴 DINERO. hz:83064746:D5: la tarjeta de esta venta quedó sin respuesta: primero se le pregunta al SERVIDOR cómo terminó.
        if (revisionDelCobroAnterior != null) return
        if (!dudaRevisada && cartViewModel.tieneCobroEnDuda()) {
            // LAZY: se anota antes de que corra, o una que terminara al instante dejaría el aviso puesto.
            revisionDelCobroAnterior = checkoutScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                cartViewModel.revisarCobroEnDuda()
                revisionDelCobroAnterior = null
                proceedToPayment(dudaRevisada = true)
            }.also { it.start() }
            return
        }
        // Se aprobó tarde. Cobrarla otra vez sería un doble cargo.
        cartViewModel.avisoDeYaCobrado()?.let {
            tituloDelAviso = "Esta venta ya se cobró"
            savedCartError = it
            return
        }
        // hz:15ec4b14:D11: nadie supo decir si pasó. Se dice y decide la cajera.
        if (!aunSinConfirmar) cartViewModel.avisoDeTarjetaSinConfirmar()?.let { tarjetaSinConfirmar = it; return }
        // hz:1c2e2347:D2 (Codex r3): la membresía sin permiso de vender se revisa DESPUÉS de la duda del cobro anterior y de
        // «Esta venta ya se cobró»: una venta ya pagada se dice primero, nunca «pide a quien pueda que la cobre».
        cartViewModel.bloqueoPorMembresia()?.let {
            tituloDelAviso = com.avoqado.pos.pos.presentation.cart.TITULO_MEMBRESIA_SIN_PERMISO
            savedCartError = it
            return
        }
        if (!cartViewModel.prepararCobroDelCarritoGuardado()) {
            savedCartError = "No se pudo preparar el cobro del carrito guardado. Intenta de nuevo."
            return
        }

        // 🔴 DINERO. Del FLUJO, no de la variable capturada: quién recibe las
        // membresías se decide con el cliente de AHORA. Mismo criterio que el
        // carrito en la firma de esta función.
        val clienteDelPaquete = cartViewModel.selectedCustomer.value
        if (!cartViewModel.capturePendingPackGrant(clienteDelPaquete?.id, cart, clienteDelPaquete?.name)) {
            savedCartError = "No se pudo guardar el paquete en este aparato. Intenta de nuevo antes de cobrar."
            return
        }
        paymentCartSnapshot = cart.paymentSnapshot()
        // 🔴 DINERO. ¿Esta venta ya tiene una orden abierta de una parte anterior?
        // Se resuelve AQUÍ, en el momento del cobro, contra el carrito real: si el
        // cajero agregó mercancía nueva el vínculo se rompe (y avisa) en vez de
        // cobrarle en silencio a la orden vieja algo que no tiene registrado.
        //
        // El resultado se congela DENTRO del carrito (`chargingAgainstOrderId`),
        // no en un `remember` de esta pantalla: así sobrevive a que se recree la
        // Activity —girar la tablet— que antes borraba el vínculo y revivía el bug.
        cartViewModel.resolvePendingSplitOrderForCharge()
        // Las hojas (la ficha cuando es hoja, la de tallas) son otra ventana y quedarían ENCIMA del cobro con su «Agregar»
        // vivo: cambiarían el carrito ya fotografiado. Pasa cuando el cobro lo abre otro, p. ej. el «No, gracias» del cliente
        // en su pantalla (pizarrón D8).
        cartViewModel.cerrarHojas()
        if (!isTablet) selectedProduct = null
        promocionEnEleccion = null
        // D9 (Codex r1, ajeno de D8 r3): la captura de peso tampoco se queda abierta debajo; en WINDOWS retenía F4 y F5 del cobro.
        capturaDePeso = null
        // D9: «¿Algo más?» no se queda montado encima del cobro (lo abrió «Dividir» con la tira minimizada, Codex D8 r3 #3): se
        // cierra como un «No, gracias», que el spec manda registrar.
        // D13: una tira que quedó viva de OTRA venta (restauraron B encima de A y la cobran con Tab + Enter) se cierra sin
        // registrarse; sólo la de esta venta se cierra como «No, gracias».
        upsellViewModel.soltarMomentoSiEsOtraVenta(cart.identidadDeVenta)
        if (upsellViewModel.moment.value != null) upsellViewModel.finish(emptyList(), 0)
        // D9 (pasada de la familia «a qué venta se le cuenta la sugerencia», Codex r6–r7): se decide AQUÍ, al fotografiar, por
        // donde pasan todos los caminos al cobro (botón, F12, «Dividir», la vuelta del motivo). La sugerencia pendiente de otra
        // venta (restauraron B encima de A) se suelta, y un cobro dividido no la convierte (como «Dividir importe»).
        upsellViewModel.soltarSiEsOtraVenta(cart.identidadDeVenta)
        if (pendingSplitConfig.type != com.avoqado.pos.payment.presentation.SplitType.FULL_PAYMENT) upsellViewModel.cancelPendingConversion()
        cartViewModel.abrirCobro()
        showPaymentFlow = true
    }

    /**
     * Cierra el momento de upsell y sigue al cobro — por CUALQUIERA de las dos
     * superficies (la tira del cajero o la pantalla del cliente).
     *
     * 🔴 Pase lo que pase, desde la tira de la cajera esto termina en `proceedToPayment()`. Un fallo al
     * agregar un postre no puede dejar al mostrador sin poder cobrar.
     *
     * 🔴 D9 (founder, 18-nov: «A», como Toast): desde la pantalla del CLIENTE sólo contesta «¿Algo más?» (agrega lo
     * elegido o no) y NO abre el cobro: lo abre la cajera con «Cobrar» cuando termina. Si el cliente lo abría, quedaba
     * encima de lo que la cajera hacía (un producto a medio agregar, un cliente a medio crear) y eso quedaba a medias.
     */
    fun resolveUpsell(accept: Boolean, desdeElCliente: Boolean = false) {
        // Del FLUJO, no de `upsellMoment` capturado: el toque pudo llegar de la
        // pantalla del cliente, fuera de esta recomposición.
        // D13 (Codex r3 #5): si el carrito ya es otra venta (restauraron B y el efecto que cierra la tira de A no ha corrido),
        // el toque de A no agrega nada a B: la tira se cierra aquí mismo, sin registrarse.
        val ventaAlTocar = cartViewModel.cartState.value.identidadDeVenta
        upsellViewModel.soltarMomentoSiEsOtraVenta(ventaAlTocar)
        val moment = upsellViewModel.moment.value ?: return
        if (!accept) {
            upsellViewModel.finish(emptyList(), 0)
            if (desdeElCliente) cartViewModel.refreshCustomerDisplay() else proceedToPayment()
            return
        }
        checkoutScope.launch {
            // D13 (Codex r4 #3): entre el toque y este trabajo pudieron restaurar otra venta. Se vuelve a mirar justo antes de
            // agregar (el acomodador agrega todo sin pausas): si ya es otra, la tira se cierra sin registrarse.
            if (cartViewModel.cartState.value.identidadDeVenta != ventaAlTocar) {
                upsellViewModel.soltarMomento()
                return@launch
            }
            // 🔴 El acomodador re-valida contra el catálogo VIVO y DEVUELVE el
            // carrito resultante. De ahí sale el snapshot, de ningún otro lado:
            // leer `cartState` aquí daría el carrito de ANTES de agregar.
            val result = runCatching {
                com.avoqado.pos.pos.domain.CounterUpsellAcceptor(cartViewModel)
                    .accept(moment.selectedCards, upsellViewModel.catalog)
            }.getOrNull()

            if (result == null) {
                upsellViewModel.finish(emptyList(), 0)
                if (desdeElCliente) cartViewModel.refreshCustomerDisplay() else proceedToPayment()
                return@launch
            }

            val addedCents = result.cart.subtotalCents - moment.cartSubtotalBefore
            upsellViewModel.finish(result.added, addedCents)
            // El cliente ve su carrito ya actualizado antes de pagar.
            cartViewModel.refreshCustomerDisplay()
            if (!desdeElCliente) proceedToPayment(result.cart)
        }
    }

    // Codex final #3: mientras se emite, el botón lo dice y no se toca; el velo del final bloquea lo demás.
    val etiquetaDelVale = when {
        areaOperationsState.issuing -> areaOperationsState.textoDeEspera
        areaOperationsState.issueWorkspace -> "Emitir vale ${cartState.totalDisplay}"
        else -> null
    }

    val admitePremio = com.avoqado.pos.customers.presentation.ventaAdmitePremio(
        cartState, yaTieneOrden = cartViewModel.hayVentaAMedias(), emiteVale = etiquetaDelVale != null,
    )
    val premioPorVer = com.avoqado.pos.customers.presentation.textoDePremiosPorCobrar(premiosDelCliente)?.takeIf { admitePremio }?.let { texto ->
        com.avoqado.pos.pos.presentation.cart.PremioPorVer(texto) {
            cartViewModel.selectedCustomer.value?.let { premioTocado = PremioTocado(it.id, cartViewModel.cartState.value.identidadDeVenta) }
        }
    }

    fun runPrimaryAction(closePhoneCart: Boolean = false) {
        // D9: un «Cobrar» que se suelta después de que el cliente abrió el cobro no ofrece otro «¿Algo más?» encima ni reinicia
        // la división (`pendingSplitConfig`) del cobro que ya está en curso.
        if (cartViewModel.cobroAbierto) return
        if (cartViewModel.detenerPorPagarDespues()) return
        if (areaOperationsState.issueWorkspace) {
            // D1: como el cobro, la copia guardada se marca justo antes de pedir el vale (si la app muere, restaurarla pregunta) y se
            // retira al quedar emitido.
            val copiaDelVale = cartState.carritoGuardadoId
            areaTicketOperations.issue(cartState, antesDeEmitir = { cartViewModel.prepararCobroDelCarritoGuardado() }) { ventaQueEmitio ->
                cartViewModel.retirarCopiaDelVale(copiaDelVale)
                // Fin de venta: el vale se emitió (J7: sólo la venta que lo emitió).
                cartViewModel.finalizarVentaSiEs(ventaQueEmitio)
                if (closePhoneCart) showIPhoneCart = false
            }
            return
        }
        // Del flujo, igual que `capturePendingPackGrant` unas líneas abajo: el
        // guard que exige cliente y la captura que lo usa no pueden leer copias
        // distintas, o se cobraría un paquete que nadie recibe.
        if (cartViewModel.hasCreditPack && cartViewModel.selectedCustomer.value == null) {
            showPackCustomerRequired = true
            return
        }
        if (closePhoneCart) showIPhoneCart = false
        pendingSplitConfig = SplitConfig()

        // Upsell "¿Algo más?" — va AQUÍ, antes de congelar el total. Si hay algo
        // que ofrecer, el cobro espera a que se resuelva la tira; si no (sin
        // reglas, perilla apagada, grupo de control, o cualquier error), sigue
        // de largo. Ofrecer un postre jamás puede impedir un cobro.
        val grupo = cartViewModel.selectedCustomer.value?.grupoId
        if (upsellViewModel.offer(cartViewModel.cartState.value, upsellContext, cartViewModel::automaticoDe, grupo, cartViewModel::ahoraDelNegocio) != null) return

        proceedToPayment()
    }

    // Teclas del POS de Windows (founder, 19-oct): F12 = el botón Cobrar (como Eleventa) y F3 = Buscar (la tecla de
    // buscar de Windows; F10 no, Windows la usa para el menú de la ventana). Con el cobro o cualquier hoja o diálogo
    // abiertos no responden. Con la búsqueda abierta, F12 tampoco y F3 sólo le regresa el cursor.
    // Al irse de «Cobrar» ya no (hz:f240839f:D18): al cambiar de pestaña convive ~700 ms con «Mesas», y soltaba la mesa que se cobra ahí.
    var seVa by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) { seVa = false; onPauseOrDispose { seVa = true } }
    // El cobro de otra cuenta («Falta $20 de $100») se abre encima en su propia ventana, que no es barrera para no apagar sus teclas: aquí
    // se apagan las de la venta de atrás (hz:15ec4b14:D13, hz:e2e4d9ec:D1).
    val cobrandoOtra by com.avoqado.pos.payment.domain.PaymentOverlayState.isPaying.collectAsState()
    AtajoDeTeclado(
        Key.F12,
        // El botón Cobrar sólo existe con artículos en el carrito (CartPanelView): sin ellos, F12 tampoco.
        activo = !cartState.isEmpty && !showPaymentFlow && !showSearch && upsellMoment == null && !areaOperationsState.issuing && !cambiandoVales &&
            cuentaDelAtajo == null && !cobrandoOtra && !seVa,
    ) {
        runPrimaryAction(closePhoneCart = true)
    }
    AtajoDeTeclado(Key.F3, activo = !showPaymentFlow && !showSearch && cuentaDelAtajo == null && !cobrandoOtra) {
        // En la ventana angosta el carrito tapa toda la venta: se cierra, como con F12 (hz:f240839f:D8).
        if (!cartViewModel.detenerPorPagarDespues()) { showIPhoneCart = false; abrirBuscador() }
    }
    // Con «Buscar» ya abierto, F3 le regresa el cursor sin tocar lo escrito: un clic en el carrito o una hoja se lo llevan (hz:f240839f:D5).
    AtajoDeTeclado(Key.F3, activo = showSearch && !showPaymentFlow && cuentaDelAtajo == null && !cobrandoOtra && !hayCapaEncima()) { cursorDeBuscar.requestFocus() }
    // Esc regresa, como en el cobro: cierra la búsqueda que abrió F3 (prueba en Windows real, 19-oct).
    AtajoDeTeclado(Key.Escape, activo = showSearch && !showPaymentFlow && !cobrandoOtra) { showSearch = false }

    // hz:15ec4b14:D13: los números de la computadora escriben en «Teclado» mientras no haya nada encima.
    val importeConTeclado = !showPaymentFlow && !cobrandoOtra && upsellMoment == null && cuentaDelAtajo == null && !seVa && !hayCapaEncima()

    if (isTablet) {
        // iPad-style: 50/50 split con entrada + carrito — o 50/25/25 cuando el
        // panel de promociones entra como TERCERA columna.
        BoxWithConstraints(modifier = Modifier.fillMaxSize().sinTeclasDetrasDelCobro { showPaymentFlow || cuentaDelAtajo != null || hayCapaEncima() }) {
            // 🔴 Manda el ancho REAL de esta superficie, no el booleano `isTablet`:
            // ese colapsa "tablet chica" y "tablet grande" en el mismo valor, y aquí
            // hay que decidir si cabe una tercera columna. Además `maxWidth` ya viene
            // sin lo que se come la barra de navegación lateral.
            val modoPanelPromos = resolverModoPanel(ajustePanelPromos, maxWidth.value.toInt())
            val pestanasTablet = ordenarPestanas(ordenGuardado, pestanasVisibles(modoPanelPromos))
            // La pestaña de promociones puede desaparecer al girar la tablet o al
            // cambiar el ajuste. Si el cajero estaba parado en ella se le devuelve a la
            // primera de su orden, en vez de dejarlo mirando una pestaña que ya no existe.
            LaunchedEffect(pestanasTablet) {
                if (selectedTab !in pestanasTablet) selectedTab = pestanasTablet.first()
            }
            com.avoqado.pos.pos.presentation.FilaConElCarrito(modifier = Modifier.fillMaxSize()) {
                // Left panel - Input area (Ajustes › Lado del carrito puede ponerlo a la derecha)
                Box(
                    modifier = Modifier
                        .weight(0.5f)
                        .fillMaxHeight()
                        .background(MaterialTheme.colorScheme.surface),
                ) {
                    if (showSearch) {
                        SearchOverlayView(
                            viewModel = cartViewModel,
                            automaticoDe = cartViewModel::automaticoDe, grupoId = selectedCustomer?.grupoId,
                            focusRequester = cursorDeBuscar,
                            teclasDeLaHoja = cartViewModel::procesarTecla,   // la hoja de tallas es otra ventana (D6)
                            onProductTap = { product, automatico ->
                                handleProductTap(product, cartViewModel, { selectedProduct = it }, abrirCapturaDePeso, automatico)
                                showSearch = false
                            },
                            onCreateProduct = if (roleManager?.canCreateProducts != false) {
                                { searchName ->
                                    showSearch = false
                                    createProductInitialName = searchName
                                    showCreateProduct = true
                                }
                            } else null,
                            onDismiss = { showSearch = false },
                        )
                    } else {
                        Column(modifier = Modifier.fillMaxSize()) {
                            // Search bar + refresh + barcode
                            SearchBarView(
                                isLoading = isLoading,
                                onSearchTap = abrirBuscador,
                                onRefresh = { cartViewModel.refreshProducts() },
                                onBarcodeScan = { showBarcodeScanner = true },
                            )

                            // Tab selector
                            TabSelectorView(
                                tabs = pestanasTablet,
                                selectedTab = selectedTab,
                                onTabSelected = { selectedTab = it },
                            )

                            // Tab content
                            when (selectedTab) {
                                InputTab.KEYPAD -> {
                                    NumericKeypadView(
                                        amountCents = amountCents,
                                        onAmountChange = { amountCents = it },
                                        onAddToCart = {
                                            if (amountCents > 0) {
                                                cartViewModel.addCustomAmount(
                                                    name = currentNote.ifBlank { "Otro importe" },
                                                    amountCents = amountCents,
                                                )
                                                amountCents = 0
                                                currentNote = ""
                                            }
                                        },
                                        onNoteTap = { showNoteDialog = true },
                                        noteText = currentNote,
                                        conTecladoFisico = importeConTeclado,
                                        useCompactSizing = true,
                                    )
                                }
                                InputTab.SHORTCUTS -> {
                                    ShortcutsGridView(
                                        cartViewModel = cartViewModel,
                                        discountsRepository = cartViewModel.discountsRepository,
                                        onCustomerSearch = openPayLaterCustomerPicker,
                                        reabrirPagarDespues = reabrirPagarDespues,
                                        onPagarDespuesReabierto = { reabrirPagarDespues = false },
                                        selectedPayLaterCustomerName = selectedCustomer?.name,
                                        onConfirmPayLater = ::confirmPayLaterOrder,
                                        onCreateItem = { showCreateProduct = true },
                                        onProductTap = { product ->
                                            handleProductTap(product, cartViewModel, { selectedProduct = it }, abrirCapturaDePeso)
                                        },
                                        canCreateProducts = roleManager?.canCreateProducts ?: true,
                                        onTarjetaDeRegalo = abrirTarjetas,
                                    )
                                }
                                InputTab.PRODUCTS -> {
                                    ProductGridView(
                                        viewModel = cartViewModel,
                                        automaticoDe = cartViewModel::automaticoDe, grupoId = selectedCustomer?.grupoId,
                                        teclasDeLaHoja = cartViewModel::procesarTecla,   // la hoja de tallas es otra ventana (D6)
                                        onProductTap = { product, automatico ->
                                            handleProductTap(
                                                product,
                                                cartViewModel,
                                                { selectedProduct = it },
                                                abrirCapturaDePeso,
                                                automatico,
                                            )
                                        },
                                        onPackTap = if (vendeMembresias) {
                                            { cartViewModel.addCreditPack(it) }
                                        } else {
                                            null
                                        },
                                        menuCategoryIds = categoriasDeLaCuadricula,
                                        onVerTodo = if (categoriasDeLaCuadricula != null) ({ verTodo = true }) else null,
                                        tileSize = tamanoTiles,
                                    )
                                }
                                InputTab.PROMOS -> {
                                    PromotionsPanel(
                                        vigentes = promociones.active,
                                        proximas = promociones.upcoming,
                                        estado = estadoPromociones,
                                        planPermitido = promosPlanPermitido,
                                        planRequerido = promosPlanRequerido,
                                        tierRequerido = promosTierRequerido,
                                        puedeAplicar = promosPuedeAplicar,
                                        onPromotionTap = onPromotionTap,
                                        onYaEmpezo = promotionsViewModel::refrescarDeFondo,
                                    )
                                }
                                InputTab.MOSAIC -> {
                                    MosaicConfigView(
                                        cartViewModel = cartViewModel,
                                        pestanasVisiblesHoy = pestanasTablet,
                                        onLayoutChanged = recargarLayout,
                                    )
                                }
                            }
                        }
                    }
                }

                // Vertical divider
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .background(MaterialTheme.colorScheme.outlineVariant),
                )

                // Middle panel - Promociones (sólo en modo columna). La entrada se
                // queda con su 50% y el 50% restante se parte entre promociones y
                // carrito: quien paga la tercera columna es el CARRITO, no la
                // cuadrícula de productos.
                // Por eso el piso estricto de la cuadrícula es 720dp
                // (ANCHO_ESTRICTO_PANEL_LATERAL_DP: 3 celdas de 120dp dentro del
                // 50%), y el umbral que usamos —960— es ese piso MÁS un margen
                // elegido a mano: a 720 cada columna lateral cae a ~180dp y la
                // tarjeta se ve apretada. Ver ANCHO_MINIMO_PANEL_LATERAL_DP.
                if (modoPanelPromos == PanelMode.SIDE_PANEL) {
                    Box(
                        modifier = Modifier
                            .weight(0.25f)
                            .fillMaxHeight()
                            .background(MaterialTheme.colorScheme.surface),
                    ) {
                        PromotionsPanel(
                            vigentes = promociones.active,
                            proximas = promociones.upcoming,
                            estado = estadoPromociones,
                            planPermitido = promosPlanPermitido,
                            planRequerido = promosPlanRequerido,
                            tierRequerido = promosTierRequerido,
                            puedeAplicar = promosPuedeAplicar,
                            onPromotionTap = onPromotionTap,
                            onYaEmpezo = promotionsViewModel::refrescarDeFondo,
                        )
                    }

                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(MaterialTheme.colorScheme.outlineVariant),
                    )
                }

                // Right panel - Cart
                Column(
                    modifier = Modifier
                        .weight(if (modoPanelPromos == PanelMode.SIDE_PANEL) 0.25f else 0.5f)
                        .fillMaxHeight(),
                ) {
                    saldoDeVales?.let { AvisoSaldoDeVales(it, onCobrar = cartViewModel::cobrarSaldoDeVales) }
                    AvisoValesSinPapel(areaOperationsState, onReimprimir = areaTicketOperations::reimprimirValeSinPapel)
                    saldoSinConfirmar?.let { AvisoSaldoSinConfirmar(it) }
                    if (buscandoCliente) AvisoBuscandoCliente()
                    Box(modifier = Modifier.weight(1f)) {
                    CartPanelView(
                        cartState = cartState,
                        onTarjetaDeRegalo = abrirTarjetas,
                        onUsarPuntos = abrirUsarPuntos,
                        onItemTap = abrirRenglon,
                        onOrderTypeChange = { cartViewModel.setOrderType(it) },
                        conTipoSinProductos = vendeComida,
                        onCharge = {
                            runPrimaryAction()
                        },
                        onClearCart = { showClearCartConfirm = true },
                        onSaveCart = {
                            if (cartViewModel.saveCurrentCart()) {
                                showSavedSnackbar = true
                            } else if (cartViewModel.pagarDespuesEnCurso.value != null) {
                                Unit // el aviso «Se está dejando esta venta para pagar después» ya salió
                            } else if (cartViewModel.vaciarBloqueadoPorAbono()) {
                                savedCartError = com.avoqado.pos.payment.presentation.VALES_CON_ABONO
                            } else if (cartViewModel.hayVentaAMedias()) {
                                savedCartError = com.avoqado.pos.pos.presentation.cart.VENTA_A_MEDIAS_NO_SE_GUARDA
                            } else if (!cartState.isEmpty && cartState.items.none { it.locked }) {
                                savedCartError = "No se pudo guardar el carrito. Sigue aquí; intenta de nuevo."
                            }
                        },
                        onAddCustomAmount = { selectedTab = InputTab.KEYPAD },
                        onRemoveItem = quitarLineaDelCarrito,
                        deshacerVales = deshacerVales,
                        onDeshacerVales = cartViewModel::deshacerCambioDeVales,
                        onDiscountTap = { showOrderDiscountSheet = true },
                        customerName = selectedCustomer?.name,
                        customerId = selectedCustomer?.id,
                        onCustomerTap = openGeneralCustomerPicker,
                        onCustomerRemove = { cartViewModel.setSelectedCustomer(null) },
                        clienteQuitable = !cartViewModel.hayVentaAMedias(),
                        sellosDelCliente = sellosDelCliente,
                        premioPorVer = premioPorVer,
                        staffName = cartState.selectedStaffName,
                        sucursal = sucursal,
                        onStaffTap = {
                            cartViewModel.fetchStaff()
                            showStaffSelector = true
                        },
                        onRemoveStampReward = { cartViewModel.setPendingStampReward(null) },
                        premioEditable = cartViewModel.puedeCambiarPremio(),
                        accionesDelCombo = accionesDelCombo(cartState),
                        avisoDescuentoDelCliente = avisoDescuentoDelCliente,
                        onQuitarDescuentoDelCliente = cartViewModel::quitarDescuentoDelCliente,
                        onAccionDescuentoDelCliente = accionDescuentoDelCliente,
                        anticiposDelCliente = anticiposDelCliente,
                        onSplitPayment = {
                            // Codex iOS r3 #1: mientras «Pagar después» manda esta venta, no se divide.
                            if (cartViewModel.detenerPorPagarDespues()) Unit
                            // Fase 2 (hz:ca384958:D3, r8 #7): el premio combo se cobra en un solo pago.
                            else if (cartViewModel.cartState.value.comboQueAplica) showComboNoSplitAlert = true
                            // Membresías grant only on FULL payment — a split sale
                            // charged the pack without ever granting credits.
                            else if (cartViewModel.hasCreditPack) showPackNoSplitAlert = true
                            // D1 (founder «B»): en tienda, dividir pide conexión con Avoqado.
                            else if (cartViewModel.detenerDividirSinConexion()) Unit
                            else showSplitPayment = true
                        },
                        referralCode = referralCodeState,
                        referralUiState = referralUiState,
                        customerSelectedForReferral = selectedCustomer != null,
                        onReferralCodeChange = { cartViewModel.onReferralCodeChange(it) },
                        onValidateReferral = { cartViewModel.validateReferralCode() },
                        onClearReferral = { cartViewModel.clearReferral() },
                        referralPlanAllowed = cartViewModel.referralPlanAllowed,
                        referralPlanLabel = cartViewModel.referralPlanLabel,
                        referralPlanTier = cartViewModel.referralPlanTier,
                        primaryActionLabel = if (cambiandoVales) "Actualizando vale…" else etiquetaDelVale,
                        primaryActionEnabled = !areaOperationsState.issuing && !cambiandoVales,
                        teclaCobrar = "F12",
                    )
                    }
                }
            }
        }
    } else {
        // iPhone-style: full-screen with bottom cart bar
        BoxWithConstraints(modifier = Modifier.fillMaxSize().sinTeclasDetrasDelCobro { showPaymentFlow || cuentaDelAtajo != null || hayCapaEncima() }) {
            // Un teléfono es siempre Compact (<600dp), o sea que el lateral SIEMPRE
            // cae a pestaña aquí. Se calcula con el ancho real igual, para no tener
            // dos reglas; y la pestaña se muestra con cualquier modo que no sea
            // HIDDEN, para que un valor inesperado no la haga desaparecer en
            // silencio en el único layout que no tiene tercera columna.
            val modoPanelPromos = resolverModoPanel(ajustePanelPromos, maxWidth.value.toInt())
            val pestanasTelefono = ordenarPestanas(
                ordenGuardado,
                pestanasVisibles(modoPanelPromos, siempreComoPestana = true),
            )
            LaunchedEffect(pestanasTelefono) {
                if (selectedTab !in pestanasTelefono) selectedTab = pestanasTelefono.first()
            }
            Column(modifier = Modifier.fillMaxSize()) {
                if (showSearch) {
                    SearchOverlayView(
                        viewModel = cartViewModel,
                        automaticoDe = cartViewModel::automaticoDe, grupoId = selectedCustomer?.grupoId,
                        focusRequester = cursorDeBuscar,
                        teclasDeLaHoja = cartViewModel::procesarTecla,   // la hoja de tallas es otra ventana (D6)
                        onProductTap = { product, automatico ->
                            handleProductTap(product, cartViewModel, { selectedProduct = it }, abrirCapturaDePeso, automatico)
                            showSearch = false
                        },
                        onCreateProduct = if (roleManager?.canCreateProducts != false) {
                            { searchName ->
                                showSearch = false
                                createProductInitialName = searchName
                                showCreateProduct = true
                            }
                        } else null,
                        onDismiss = { showSearch = false },
                        llevas = cartState.takeIf { !it.isEmpty }?.let { "Carrito (${it.itemCount})" },
                    )
                } else {
                    // Search bar
                    SearchBarView(
                        isLoading = isLoading,
                        onSearchTap = abrirBuscador,
                        onRefresh = { cartViewModel.refreshProducts() },
                        onBarcodeScan = { showBarcodeScanner = true },
                    )

                    // hz:0dc01bdd:D3 (Codex r1 #5): en el teléfono el carrito vacío no se puede abrir; se elige aquí.
                    TipoDeLaVenta(cartState.orderType, vendeComida, Modifier.padding(bottom = AvoqadoTheme.spacing.md)) { cartViewModel.setOrderType(it) }

                    // Tab selector
                    TabSelectorView(
                        tabs = pestanasTelefono,
                        selectedTab = selectedTab,
                        onTabSelected = { selectedTab = it },
                    )

                    // Tab content
                    Box(modifier = Modifier.weight(1f)) {
                        when (selectedTab) {
                            InputTab.KEYPAD -> {
                                NumericKeypadView(
                                    amountCents = amountCents,
                                    onAmountChange = { amountCents = it },
                                    onAddToCart = {
                                        if (amountCents > 0) {
                                            cartViewModel.addCustomAmount(
                                                name = currentNote.ifBlank { "Otro importe" },
                                                amountCents = amountCents,
                                            )
                                            amountCents = 0
                                            currentNote = ""
                                        }
                                    },
                                    onNoteTap = { showNoteDialog = true },
                                    noteText = currentNote,
                                    conTecladoFisico = importeConTeclado,
                                    useCompactSizing = false,
                                )
                            }
                            InputTab.SHORTCUTS -> {
                                ShortcutsGridView(
                                    cartViewModel = cartViewModel,
                                    discountsRepository = cartViewModel.discountsRepository,
                                    onCustomerSearch = openPayLaterCustomerPicker,
                                    reabrirPagarDespues = reabrirPagarDespues,
                                    onPagarDespuesReabierto = { reabrirPagarDespues = false },
                                    selectedPayLaterCustomerName = selectedCustomer?.name,
                                    onConfirmPayLater = ::confirmPayLaterOrder,
                                    onCreateItem = { showCreateProduct = true },
                                    onProductTap = { product ->
                                        handleProductTap(product, cartViewModel, { selectedProduct = it }, abrirCapturaDePeso)
                                    },
                                    canCreateProducts = roleManager?.canCreateProducts ?: true,
                                    onTarjetaDeRegalo = abrirTarjetas,
                                )
                            }
                            InputTab.PRODUCTS -> {
                                ProductGridView(
                                    viewModel = cartViewModel,
                                    automaticoDe = cartViewModel::automaticoDe, grupoId = selectedCustomer?.grupoId,
                                    teclasDeLaHoja = cartViewModel::procesarTecla,   // la hoja de tallas es otra ventana (D6)
                                    onProductTap = { product, automatico ->
                                        handleProductTap(
                                            product,
                                            cartViewModel,
                                            { selectedProduct = it },
                                            abrirCapturaDePeso,
                                            automatico,
                                        )
                                    },
                                    onPackTap = if (vendeMembresias) ({ cartViewModel.addCreditPack(it) }) else null,
                                    menuCategoryIds = categoriasDeLaCuadricula,
                                    onVerTodo = if (categoriasDeLaCuadricula != null) ({ verTodo = true }) else null,
                                    tileSize = tamanoTiles,
                                )
                            }
                            InputTab.PROMOS -> {
                                PromotionsPanel(
                                    vigentes = promociones.active,
                                    proximas = promociones.upcoming,
                                    estado = estadoPromociones,
                                    planPermitido = promosPlanPermitido,
                                    planRequerido = promosPlanRequerido,
                                    tierRequerido = promosTierRequerido,
                                    puedeAplicar = promosPuedeAplicar,
                                    onPromotionTap = onPromotionTap,
                                    onYaEmpezo = promotionsViewModel::refrescarDeFondo,
                                )
                            }
                            InputTab.MOSAIC -> {
                                MosaicConfigView(
                                    cartViewModel = cartViewModel,
                                    pestanasVisiblesHoy = pestanasTelefono,
                                    onLayoutChanged = recargarLayout,
                                )
                            }
                        }
                    }

                    saldoDeVales?.let { AvisoSaldoDeVales(it, onCobrar = cartViewModel::cobrarSaldoDeVales) }
                    AvisoValesSinPapel(areaOperationsState, onReimprimir = areaTicketOperations::reimprimirValeSinPapel)
                    saldoSinConfirmar?.let { AvisoSaldoSinConfirmar(it) }
                    if (buscandoCliente) AvisoBuscandoCliente()

                    // Bottom cart bar (iPhone only)
                    if (!cartState.isEmpty) {
                        IPhoneCartBar(
                            itemCount = cartState.itemCount,
                            total = cartState.totalDisplay, // lo mismo que «Cobrar» adentro (hz:2eb4740a:D14)
                            onClick = { showIPhoneCart = true },
                        )
                    }
                }
            }
        }
    }

    // Product detail panel overlay
    selectedProduct?.let { elegido ->
        val product = productoDeLaFicha(elegido)
        // La barrera la pone la propia ficha (HojaConAtajo): Esc la cierra (D20) y F12/F3 esperan. Otra aquí dejaría dos
        // barreras y Esc no respondería.
        val discounts by cartViewModel.discountsRepository.discounts.collectAsState()
        // hz:3f9045b4:D2: al abrir la ficha se vuelve a pedir la lista (un cupón puesto en pleno turno ya no sale).
        LaunchedEffect(product.id) { cartViewModel.discountsRepository.fetchDiscounts(enFondo = true) }
        // El que enseña la ficha es el que entra (hz:3d4be3d8:D3).
        val automatico = remember(product.id, selectedCustomer?.grupoId) { cartViewModel.automaticoDe(product) }
        ProductDetailPanel(
            product = product,
            isTablet = isTablet,
            automatico = automatico,
            lugar = -1, // se pinta debajo de los demás paneles y del peso, aunque la pistola la abra después
            // hz:3f9045b4:D2: los de cupón no se ofrecen por producto; se dan con su código.
            discounts = discounts.filter { it.seOfreceEnCaja },
            ahora = cartViewModel::ahoraDelNegocio,
            motivos = cartViewModel.motivosDeDescuento,
            // D40 (Codex r1 #3/#4): con vales por área la venta puede salir por el vale, que no lleva la nota de cada parte.
            conNotaPorParte = areaOperationsState.settings?.areaTickets?.let { it.entitled && it.enabled } != true,
            conNotasRapidas = vendeComida,
            onAddToCart = { quantity, modifiers, note, isCortesia, cortesiaReason, priceAdj, discountId, motivo ->
                // D8 (Codex r1): si el cobro ya se abrió (el «No, gracias» del cliente ganó por un instante a este toque), lo
                // de la ficha no entra al carrito ya fotografiado para cobrar: la ficha se cierra y se agrega al terminar.
                if (cartViewModel.cobroAbierto) {
                    selectedProduct = null
                    return@ProductDetailPanel
                }
                cartViewModel.addProductWithModifiers(
                    product = product,
                    quantity = quantity,
                    modifiers = modifiers,
                    note = note,
                    isCortesia = isCortesia,
                    cortesiaReason = cortesiaReason,
                    priceAdjustment = priceAdj,
                    // El descuento COMPLETO, no su id: la línea congela tipo y
                    // valor para cobrar lo mismo que el server va a registrar.
                    // Antes sólo viajaba el id y el carrito cobraba precio de
                    // lista mientras la orden quedaba rebajada.
                    discount = discountId?.let { id -> discounts.firstOrNull { it.id == id } },
                    motivo = motivo,
                    automatico = automatico,
                )
                selectedProduct = null
            },
            onDismiss = { selectedProduct = null },
            aMedias = { fichaAMedias = it },
            // Encargo 1afe04: se lee al abrir el producto (otra persona pudo entrar con su PIN).
            ajusteDePrecio = remember(product.id) { cartViewModel.accesoAlAjusteDePrecio() },
            // En el teléfono la ficha es otra ventana: sin esto, la pistola no llegaba con ella abierta (D5).
            teclasDeLaHoja = cartViewModel::procesarTecla,
        )
    }

    // Venta por peso: panel de captura de peso (báscula/manual) para productos soldByWeight.
    capturaDePeso?.let { captura -> key(captura.apertura) {
        val product = captura.product
        // La barrera la pone el propio panel (HojaConAtajo): F12 ahí es «Agregar», no Cobrar.
        // D7 (Codex D7 r1 #3): por APERTURA, no por producto: reabrir el mismo producto en el mismo cuadro vuelve a arrancar la
        // báscula (y `key` deja vacíos su peso tecleado y su «ya agregado»).
        LaunchedEffect(captura.apertura, areaOperationsState.settings?.scaleIntegration) {
            scaleCaptureViewModel.start(areaOperationsState.settings?.scaleIntegration)
        }
        // El que enseña esta ventana es el que entra (hz:3d4be3d8:D3).
        val automatico = remember(selectedCustomer?.grupoId) { cartViewModel.automaticoDe(product) }
        WeightCapturePanel(
            product = product,
            isTablet = isTablet,
            automatico = automatico,
            lugar = 0, // encima de la ficha, debajo de los demás
            scaleState = scaleState,
            avisoDeEtiqueta = captura.avisoDeEtiqueta,
            onRetryScale = scaleCaptureViewModel::retry,
            onAdd = { weightKg ->
                // D8 (Codex r2): con el cobro abierto (su F12 en WINDOWS, o un toque que le ganó al «No, gracias») el peso no
                // entra al carrito ya fotografiado; la captura se cierra como siempre y se pesa otra vez al terminar.
                // D7 (Codex D7 r2 #2): sólo la captura que sigue abierta (el panel de una apertura vieja sigue un cuadro en pantalla).
                if (!cartViewModel.cobroAbierto && capturaDePeso?.apertura == captura.apertura) {
                    cartViewModel.addProductByWeight(product, weightKg, automatico)
                }
            },
            onDismiss = {
                // Sólo la captura que sigue abierta: la X de un panel viejo no cierra la siguiente.
                if (capturaDePeso?.apertura == captura.apertura) {
                    scaleCaptureViewModel.stop()
                    capturaDePeso = null
                }
            },
        )
    } }

    // Promociones: hoja de elección, aviso al quitar y celebración al agregar.
    promocionEnEleccion?.let { promo ->
        PromotionSheet(
            promocion = promo,
            onDismiss = { promocionEnEleccion = null },
            gruposDeLaPieza = gruposDeLaPieza,
            onConfirm = { selecciones, extras ->
                // D8: con el cobro abierto, el combo no entra al carrito ya fotografiado (la hoja es otra ventana, encima).
                if (!cartViewModel.cobroAbierto) agregarPromocion(promo, selecciones, extras)
                promocionEnEleccion = null
            },
            courses = if (promotionsViewModel.usesServiceCourses) comboCourses else emptyList(),
            courseNotice = if (promotionsViewModel.usesServiceCourses) comboCourseNotice else null,
            onConfirmWithCourses = if (promotionsViewModel.usesServiceCourses) { selections, times, extras ->
                if (cartViewModel.cobroAbierto) promocionEnEleccion = null
                else if (cartViewModel.aplicarPromocion(
                        promo, selections, times,
                        extras = extras,
                        piezasConExtras = com.avoqado.pos.pos.presentation.promotions.piezasConExtras(promo, selections, gruposDeLaPieza),
                    )
                ) {
                    promocionAgregada = promo.name
                    promocionEnEleccion = null
                } else promocionNoAgregada = promo.name
            } else null,
        )
    }

    promocionAQuitar?.let { linea ->
        AvoqadoDialog(
            title = "¿Quitar ${linea.promotionName ?: "la promoción"}?",
            description = "Se quitará el combo completo: todos sus productos salen del carrito.",
            onDismiss = { promocionAQuitar = null },
            actionButton = {
                PrimaryButton(
                    text = "Quitar combo",
                    destructive = true,
                    fullWidth = true,
                    onClick = {
                        linea.promotionInstanceId?.let { cartViewModel.quitarPromocion(it) }
                        promocionAQuitar = null
                        selectedCartItem = null
                    },
                )
            },
            content = {},
        )
    }

    // Sale de la cuenta de AHORA: si un latido ya se llevó el renglón, la ventana se cierra sola.
    renglonDeValeAbierto?.let { com.avoqado.pos.pos.presentation.cart.renglonDeVale(cartState.items, it) }?.let { renglon ->
        val pedir = { cambio: com.avoqado.pos.pos.presentation.cart.CambioDeVale ->
            cartViewModel.cambiarVales(listOf(cambio), alTerminar = { if (renglonDeValeAbierto == renglon.itemId) renglonDeValeAbierto = null })
        }
        com.avoqado.pos.pos.presentation.cart.VentanaDelRenglonDeVale(
            renglon = renglon,
            cambiando = cambiandoVales,
            onDejar = { piezas -> pedir(renglon.quedarCon(piezas)) },
            onQuitarVale = { pedir(com.avoqado.pos.pos.presentation.cart.quitarElVale(cartState.items, renglon.valeId)) },
            onCerrar = { renglonDeValeAbierto = null },
        )
    }

    promocionAgregada?.let { nombre ->
        AvoqadoSuccessToast(
            message = "¡Combo agregado!",
            subtitle = nombre,
            onDismiss = { promocionAgregada = null },
        )
    }

    promocionNoAgregada?.let { nombre ->
        AvoqadoWarningToast(
            message = "No se pudo agregar la promoción",
            subtitle = "$nombre no trae opciones que aplicar. Revísala en el dashboard.",
            onDismiss = { promocionNoAgregada = null },
        )
    }

    if (mostrarHojaDeTarjetas && hojaDeTarjetas.mosaicoVisible) {
        com.avoqado.pos.giftcards.presentation.HojaDeTarjetaDeRegalo(
            hoja = hojaDeTarjetas,
            onVender = vender@{
                if (cartViewModel.hayConsultasDeCodigo || com.avoqado.pos.giftcards.domain.LectorParaTarjetas.abierta.value) return@vender
                // D9 (Codex r2 #8): mientras «Pagar después» manda la venta, su rechazo la regresa al carrito: no se vende otra cosa.
                if (cartViewModel.detenerPorPagarDespues()) return@vender
                tarjetasViewModel.alAbrir(cartViewModel.cartState.value.isEmpty)
                val venue = tarjetasViewModel.venueActual
                val ajustes = venue?.let(tarjetasViewModel::ajustesParaVender)
                if (venue != null && ajustes != null) {
                    if (upsellViewModel.moment.value != null) upsellViewModel.finish(emptyList(), 0)   // D9 (Codex r1)
                    cartViewModel.abrirCobro()
                    mostrarHojaDeTarjetas = false
                    aperturaDeTarjetas = kotlinx.serialization.json.Json.encodeToString(Triple(venue, ajustes, java.util.UUID.randomUUID().toString()))
                }
            },
            onConsultar = consultar@{
                if (cartViewModel.hayConsultasDeCodigo || cartViewModel.cobroAbierto || !tarjetasViewModel.hoja.value.consultar.habilitada) return@consultar
                val venue = tarjetasViewModel.venueActual ?: return@consultar
                com.avoqado.pos.giftcards.domain.LectorParaTarjetas.abrir()
                mostrarHojaDeTarjetas = false
                consultaDeTarjeta = venue to null
            },
            onDismiss = { mostrarHojaDeTarjetas = false },
            prendiendo = prendiendoTarjetas,
            errorAlPrender = errorAlPrenderTarjetas,
            onPrender = tarjetasViewModel::prender,
            onLimpiarError = tarjetasViewModel::limpiarErrorAlPrender,
        )
    }

    if (tarjetasPrendidas) {
        AvoqadoSuccessToast(
            message = com.avoqado.pos.giftcards.domain.TextosDeTarjetas.PRENDER_LISTO,
            onDismiss = tarjetasViewModel::avisoDePrendidasVisto,
        )
    }

    LaunchedEffect(consultaDeTarjeta) {
        if (consultaDeTarjeta != null) {
            paymentFlowViewModel.startPaymentFlow(cartViewModel.getCartForPayment(), resumeOrderId = cartViewModel.cuentaLigada())
            paymentFlowViewModel.configurarSaldo(ventaViva = { cartViewModel.cartState.value })
            paymentFlowViewModel.actualizarFilaDeSaldo(refrescar = true)
        }
    }
    com.avoqado.pos.giftcards.presentation.VentaPorRecuperar(cartViewModel)
    // Codex r9: también los cobros de pantalla completa que no usan el carrito (la hoja de tarjetas de regalo, vender o
    // consultar una, cobrar una cuenta con saldo): el aviso de la clase no sale encima de ninguno.
    ClasePendiente(
        cartViewModel,
        enCobro = showPaymentFlow || mostrarHojaDeTarjetas || ventaDeTarjetas != null || consultaDeTarjeta != null ||
            cuentaConSaldoVisible != null,
    )
    // hz:a5bfa5e4:D6 (plan B): tras un abono con saldo, la caja pasa directo a la cuenta («Ya pagó $80… · Falta $20 de $100 · Cobrar»);
    // la comanda y el ticket salen cuando quede pagada. Si la cajera sale sin cobrarlo, un aviso le dice dónde quedó y la deja volver.
    cuentaConSaldoVisible?.let { id ->
        com.avoqado.pos.payment.presentation.CobroDeCuentaScreen(id, externalIdDeLaCuenta = externalIdDelAbono.takeIf { ordenDelAbono == id }, avisoAlAbrir = avisoDelAbono,
            onSalirConSaldoPendiente = { cuentaQueQuedoAbierta = id },
            onSalir = { cierre ->
                cuentaConSaldoVisible = null; avisoDelAbono = null
                saldoRegresado = cierre == com.avoqado.pos.payment.presentation.CierreDeCuenta.CANCELADA
                if (cierre != com.avoqado.pos.payment.presentation.CierreDeCuenta.ABIERTA) externalIdDelAbono = null
            })
    }
    if (saldoRegresado) AvoqadoSuccessToast(
        message = com.avoqado.pos.giftcards.domain.TextosDeTarjetas.SALDO_REGRESADO,
        subtitle = com.avoqado.pos.giftcards.domain.TextosDeTarjetas.SALDO_REGRESADO_DETALLE,
        onDismiss = { saldoRegresado = false },
        durationMs = 4000L,
    )
    cuentaQueQuedoAbierta?.takeIf { cuentaConSaldoVisible == null }?.let { id ->
        AvoqadoWarningToast(
            message = com.avoqado.pos.giftcards.domain.TextosDeTarjetas.CUENTA_QUEDO_ABIERTA,
            onDismiss = { cuentaQueQuedoAbierta = null },
            durationMs = 8000L,
            primaryLabel = "Ver cuenta",
            onPrimary = { cuentaQueQuedoAbierta = null; cuentaConSaldoVisible = id },
            secondaryLabel = "Cerrar",
        )
    }

    consultaDeTarjeta?.takeIf { hojaDeTarjetas.mosaicoVisible }?.let { (venue, prueba) ->
        // hz:7fab3d27:D1: la consulta arranca el cobro para leer el saldo y el cliente ve su propina; al cerrarla vuelve a ver su compra.
        val cerrarLaConsulta = { consultaDeTarjeta = null; if (!showPaymentFlow) cartViewModel.refreshCustomerDisplay() }
        androidx.compose.ui.window.Dialog(onDismissRequest = cerrarLaConsulta,
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
            com.avoqado.pos.designsystem.components.ImmersiveWindow()
            com.avoqado.pos.designsystem.components.VentanaSigueElGiro()
            Box(Modifier.fillMaxSize().anilloDeFoco()) { com.avoqado.pos.giftcards.presentation.ConsultarSaldoScreen(
                venueId = venue, ajustes = tarjetasViewModel.ajustesParaConsultar(venue), prueba = prueba,
                hayVentaAbierta = paymentFlowViewModel.conductaDelSaldo.collectAsState().value.habilitada,
                onCerrar = cerrarLaConsulta, onCobrarConEsta = cobrarConEsta@{ tarjeta ->
                    // D9 (Codex r1 #10): si otro abrió el cobro con la consulta abierta, no se le cambia la tarjeta ni el saldo.
                    if (cartViewModel.avisarSiElCobroEstaAbierto()) { consultaDeTarjeta = null; return@cobrarConEsta }
                    val desde = paymentFlowViewModel.toqueActual // D7 v21 (r22 #6): el toque de «Cobrar con esta», antes del refresco
                    checkoutScope.launch { paymentFlowViewModel.abrirSaldoDesdeConsultar(tarjeta, desde) respuesta@{
                        // D9 (Codex r3 #7): si la cajera cerró la consulta y abrió otro cobro mientras respondía, la tarjeta no
                        // se le pone encima a ése.
                        if (cartViewModel.avisarSiElCobroEstaAbierto()) { consultaDeTarjeta = null; return@respuesta }
                        tarjetaPreseleccionada = it; consultaDeTarjeta = null; proceedToPayment()
                        if (!seQuedaLaTarjetaElegida(showPaymentFlow, motivosPorPedir != null)) tarjetaPreseleccionada = null
                    } }
                }) }
        }
    }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { com.avoqado.pos.giftcards.domain.LectorParaTarjetas.cerrar() } }
    // Como Inventario y Mesas: con la ventana del peso abierta, la báscula se suelta al quitarse la pantalla, no cuando se cierre después.
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { if (capturaDePeso != null) scaleCaptureViewModel.stop() } }

    ventaDeTarjetas?.let { (venue, ajustes, apertura) ->
        androidx.compose.ui.window.Dialog(onDismissRequest = { aperturaDeTarjetas = null },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
            com.avoqado.pos.designsystem.components.ImmersiveWindow()
            com.avoqado.pos.designsystem.components.VentanaSigueElGiro()
            Box(Modifier.fillMaxSize().anilloDeFoco()) { com.avoqado.pos.giftcards.presentation.VenderTarjetaScreen(venue, ajustes, apertura,
                onSalir = { aperturaDeTarjetas = null },
                onCuentaCancelada = { cuentaDeTarjetasCancelada = true },
                onResultadoPendiente = { orderId ->
                    aperturaDeTarjetas = null
                    onResultadoDeTarjetas(orderId)
                }) }
        }
    }
    if (cuentaDeTarjetasCancelada) com.avoqado.pos.designsystem.components.AvoqadoSuccessToast(
        message = "Cuenta cancelada", onDismiss = { cuentaDeTarjetasCancelada = false })

    // f998c8: la ventana del motivo (la última puerta antes de cobrar o de «Pagar después»).
    motivosPorPedir?.let { (faltan, siguiente) ->
        com.avoqado.pos.pos.presentation.components.DialogoMotivoDeDescuento(
            motivos = cartViewModel.motivosDeDescuento.lista,
            titulo = if (faltan.size == 1) "Falta el motivo del descuento" else "Faltan motivos de descuentos",
            detalle = faltan,
            textoConfirmar = "Continuar",
            onConfirmar = { motivo ->
                cartViewModel.ponerMotivoEnLoQueFalta(motivo)
                motivosPorPedir = null
                siguiente()
                // Codex rumbo A r2 #4: si «Continuar» tampoco abre el cobro (otra puerta lo frenó), la tarjeta elegida no se queda.
                if (!seQuedaLaTarjetaElegida(showPaymentFlow, motivosPorPedir != null)) tarjetaPreseleccionada = null
            },
            // D9 (Codex r5 #2): sin motivo no hay cobro: la tarjeta de regalo elegida no se queda para la siguiente venta.
            onCancelar = { motivosPorPedir = null; tarjetaPreseleccionada = null },
        )
    }
    // f998c8: el motivo del ajuste de precio de un producto que ya estaba en el carrito.
    ajusteEsperandoMotivo?.let { (itemId, precio) ->
        com.avoqado.pos.pos.presentation.components.DialogoMotivoDeDescuento(
            motivos = cartViewModel.motivosDeDescuento.lista,
            titulo = "Motivo del ajuste de precio",
            detalle = listOfNotNull(cartViewModel.cartState.value.items.find { it.id == itemId }?.name),
            textoConfirmar = "Aplicar ajuste",
            onConfirmar = { motivo ->
                cartViewModel.updateItemPriceAdjustment(itemId, precio, motivo)
                ajusteEsperandoMotivo = null
                selectedCartItem = cartViewModel.cartState.value.items.find { it.id == itemId }
            },
            onCancelar = { ajusteEsperandoMotivo = null },
        )
    }

    // iPhone full-screen cart sheet (matching iOS fullScreenCover)
    if (showIPhoneCart) {
        IPhoneCartSheet(
            cartState = cartState,
            buscandoCliente = buscandoCliente,
            saldoSinConfirmar = saldoSinConfirmar,
            onTarjetaDeRegalo = abrirTarjetas?.let { abrir -> {
                showIPhoneCart = false
                abrir()
            } },
            onUsarPuntos = abrirUsarPuntos?.let { abrir -> {
                showIPhoneCart = false
                abrir()
            } },
            onItemTap = abrirRenglon,
            onOrderTypeChange = { cartViewModel.setOrderType(it) },
            conTipoSinProductos = vendeComida,
            onCharge = {
                runPrimaryAction(closePhoneCart = true)
            },
            onClearCart = { showClearCartConfirm = true },
            onSaveCart = {
                if (cartViewModel.saveCurrentCart()) {
                    showSavedSnackbar = true
                } else if (cartViewModel.pagarDespuesEnCurso.value != null) {
                    Unit // el aviso «Se está dejando esta venta para pagar después» ya salió
                } else if (cartViewModel.vaciarBloqueadoPorAbono()) {
                    savedCartError = com.avoqado.pos.payment.presentation.VALES_CON_ABONO
                } else if (cartViewModel.hayVentaAMedias()) {
                    savedCartError = com.avoqado.pos.pos.presentation.cart.VENTA_A_MEDIAS_NO_SE_GUARDA
                } else if (!cartState.isEmpty && cartState.items.none { it.locked }) {
                    savedCartError = "No se pudo guardar el carrito. Sigue aquí; intenta de nuevo."
                }
            },
            onAddCustomAmount = {
                showIPhoneCart = false
                selectedTab = InputTab.KEYPAD
            },
            onRemoveItem = quitarLineaDelCarrito,
            deshacerVales = deshacerVales,
            onDeshacerVales = cartViewModel::deshacerCambioDeVales,
            onDiscountTap = {
                // Mismo patrón que dividir cuenta: el carrito de teléfono ocupa
                // la pantalla completa, así que se cierra ANTES o la hoja del
                // descuento queda detrás y el renglón parece no hacer nada.
                showIPhoneCart = false
                showOrderDiscountSheet = true
            },
            staffName = cartState.selectedStaffName,
            sucursal = sucursal,
            onStaffTap = {
                cartViewModel.fetchStaff()
                showStaffSelector = true
            },
            onRemoveStampReward = { cartViewModel.setPendingStampReward(null) },
            premioEditable = cartViewModel.puedeCambiarPremio(),
            accionesDelCombo = accionesDelCombo(cartState),
            avisoDescuentoDelCliente = avisoDescuentoDelCliente,
            onQuitarDescuentoDelCliente = cartViewModel::quitarDescuentoDelCliente,
            onAccionDescuentoDelCliente = accionDescuentoDelCliente,
            anticiposDelCliente = anticiposDelCliente,
            onSplitPayment = {
                // Membresías grant only on FULL payment — mismo guard que en tablet.
                if (cartViewModel.detenerPorPagarDespues()) {
                    // Codex iOS r3 #1: mientras «Pagar después» manda esta venta, no se divide (lo dice el aviso).
                } else if (cartViewModel.cartState.value.comboQueAplica) {
                    showComboNoSplitAlert = true // fase 2 (r9 #12): el combo se cobra en un solo pago
                } else if (cartViewModel.hasCreditPack) {
                    showPackNoSplitAlert = true
                } else if (cartViewModel.detenerDividirSinConexion()) {
                    // D1 (founder «B»): en tienda, dividir pide conexión con Avoqado.
                } else {
                    // 🔴 El carrito de teléfono ocupa la pantalla completa: hay que
                    // cerrarlo ANTES de abrir la hoja de dividir, o la hoja queda
                    // detrás y el renglón parece no hacer nada. Mismo patrón que
                    // `onAddCustomAmount` y `onCharge(closePhoneCart = true)`.
                    showIPhoneCart = false
                    showSplitPayment = true
                }
            },
            customerName = selectedCustomer?.name,
            customerId = selectedCustomer?.id,
            onCustomerTap = openGeneralCustomerPicker,
            onCustomerRemove = { cartViewModel.setSelectedCustomer(null) },
            clienteQuitable = !cartViewModel.hayVentaAMedias(),
            sellosDelCliente = sellosDelCliente,
            premioPorVer = premioPorVer,
            referralCode = referralCodeState,
            referralUiState = referralUiState,
            customerSelectedForReferral = selectedCustomer != null,
            onReferralCodeChange = { cartViewModel.onReferralCodeChange(it) },
            onValidateReferral = { cartViewModel.validateReferralCode() },
            onClearReferral = { cartViewModel.clearReferral() },
            referralPlanAllowed = cartViewModel.referralPlanAllowed,
            referralPlanLabel = cartViewModel.referralPlanLabel,
            referralPlanTier = cartViewModel.referralPlanTier,
            onDismiss = { showIPhoneCart = false },
            primaryActionLabel = if (cambiandoVales) "Actualizando vale…" else etiquetaDelVale,
            primaryActionEnabled = !areaOperationsState.issuing && !cambiandoVales,
        )
    }

    // Cart item detail overlay (matching iOS: side panel on tablet, sheet on phone)
    // 🔴 Va DESPUÉS del carrito de teléfono, que es opaco: antes del carrito se dibujaba debajo y tocar un renglón no hacía nada (hz:94a235df:D8).
    selectedCartItem?.let { item ->
        // La barrera la pone el propio panel (HojaConAtajo): Esc lo cierra (D20) y F12/F3 esperan.
        CartItemDetailPanel(
            item = item,
            isTablet = isTablet,
            tipoDeLaVenta = cartState.orderType.takeIf { vendeComida },
            onUpdateQuantity = { newQty ->
                cartViewModel.updateQuantity(item.id, newQty)
                // Refresh state
                selectedCartItem = cartViewModel.cartState.value.items.find { it.id == item.id }
            },
            // Con el cobro abierto o una parte ya cobrada el precio no se mueve: sin botón, como el premio y el descuento del cliente.
            onCambiarAutomatico = { quitar: Boolean ->
                if (quitar) cartViewModel.quitarAutomatico(item.id) else cartViewModel.volverAPonerAutomatico(item.id)
                selectedCartItem = cartViewModel.cartState.value.items.find { it.id == item.id }
            }.takeIf { !cartViewModel.cobroAbierto && !cartViewModel.precioYaDecidido() },
            onUpdateNote = { note ->
                cartViewModel.updateItemNote(item.id, note)
                selectedCartItem = cartViewModel.cartState.value.items.find { it.id == item.id }
            },
            onToggleCortesia = { isCortesia, reason ->
                cartViewModel.updateItemCortesia(item.id, isCortesia, reason)
                selectedCartItem = cartViewModel.cartState.value.items.find { it.id == item.id }
            },
            onUpdatePriceAdjustment = { priceCents ->
                // f998c8: un ajuste nuevo con «Pedir motivo» espera su motivo; quitarlo no pide nada.
                if (priceCents != null && cartViewModel.motivosDeDescuento.sePide && !item.isCortesia) {
                    ajusteEsperandoMotivo = item.id to priceCents
                } else {
                    cartViewModel.updateItemPriceAdjustment(item.id, priceCents)
                }
                selectedCartItem = cartViewModel.cartState.value.items.find { it.id == item.id }
            },
            onDelete = {
                quitarLineaDelCarrito(item.id)
                selectedCartItem = null
            },
            onDismiss = { selectedCartItem = null },
        )
    }

    if (showStaffSelector) {
        StaffSelectorSheet(
            staff = staffOptions,
            selectedStaffId = cartState.selectedStaffId,
            isLoading = isStaffLoading,
            error = staffError,
            onStaffSelected = { staff ->
                cartViewModel.selectStaff(staff.id, staff.fullName)
            },
            onDismiss = { showStaffSelector = false },
        )
    }

    if (showOrderDiscountSheet) {
        com.avoqado.pos.pos.presentation.cart.OrderDiscountSheet(
            cartViewModel = cartViewModel,
            discountsRepository = cartViewModel.discountsRepository,
            onDismiss = { showOrderDiscountSheet = false },
        )
    }

    // 🔴 UN solo manejador para la cámara y para el lector de pistola: el `when` sobre
    // `ScannedBarcodeResult` vive aquí una vez. Duplicarlo por canal de entrada es
    // exactamente el defecto que tuvo el servidor con los sellos (tarjeta sí, efectivo no).
    // «Falta $20 de $100» tapa la venta: lo leído entraba sin que nadie lo viera (hz:f61f7158:D1). Se ignora, como con cualquier cobro abierto.
    val cobrandoOtraCuenta = { com.avoqado.pos.payment.domain.PaymentOverlayState.isPaying.value }
    val manejarLectura: (String, String?) -> Unit = manejar@{ barcode, lecturaUs ->
        if (com.avoqado.pos.giftcards.domain.LectorParaTarjetas.abierta.value) return@manejar
        if (cobrandoOtraCuenta()) showBarcodeScanner = false // la cámara no vuelve a leer hasta abrirla otra vez
        if (!codigoEntraALaVenta(cobroAbierto = cobrandoOtraCuenta() || revisionDelCobroAnterior != null || showPaymentFlow || cartViewModel.cobroAbierto || aperturaDeTarjetas != null, emitiendoVale = areaOperationsState.issuing)) return@manejar
        if (borraLoEscrito(fichaAMedias, isTablet, abreLaFicha = false)) return@manejar
        showBarcodeScanner = false
        checkoutScope.launch {
            val entra = {
                codigoEntraALaVenta(cobroAbierto = cobrandoOtraCuenta() || revisionDelCobroAnterior != null || showPaymentFlow || cartViewModel.cobroAbierto || aperturaDeTarjetas != null || cartViewModel.cuentaDelAtajo.value != null, emitiendoVale = areaOperationsState.issuing)
            }
            // El cliente de ANTES de la consulta: si el cajero lo quitó o eligió otro mientras respondía, su toque gana
            // y la tarjeta escaneada no se vuelve a ligar (Codex, cliente en cobrar r3 #1).
            val clienteAlEscanear = cartViewModel.selectedCustomer.value?.id
            // hz:9520ac8a:D4 · B (Codex B r3 #1, r4 #1): si mientras respondía la cajera eligió cliente (aunque sea la misma con los
            // mismos datos), esta lectura ya es vieja: no se aplica NADA de ella (ni la liga ni su ficha).
            val revisionAlEscanear = cartViewModel.revisionDeCliente
            // D8 (Codex r3 #1): y la VENTA. Tras «Vaciar» a media lectura, la venta nueva (también sin cliente) no recibe la tarjeta
            // que se leyó para la anterior: se vuelve a escanear para ella.
            val ventaAlEscanear = cartViewModel.cartState.value.identidadDeVenta
            val tarjetaSigueVigente = {
                tarjetaLeidaSeAplica(clienteAlEscanear, ventaAlEscanear, cartViewModel.selectedCustomer.value?.id, cartViewModel.cartState.value.identidadDeVenta) &&
                    cartViewModel.revisionDeCliente == revisionAlEscanear
            }
            // D7: la captura de peso abierta AL LEER; sólo en ella avisa su etiqueta. «Agregar» no espera a la lectura (Codex D7
            // r5 #1: esperar descartaba el toque y la porción se perdía al pasar al siguiente producto): si la cajera lo toca antes
            // de que la etiqueta de esa misma pieza termine de leerse, entran las dos, como en develop.
            val capturaAlLeer = capturaDePeso
            // D39 v3 (Codex v3-r2 #7, C1-r1 #7): con la cuenta del atajo abierta encima, o mientras se guarda, ni se resuelve el código
            // (un vale se apartaría abajo).
            if (cartViewModel.cuentaDelAtajo.value != null || cartViewModel.pagarDespuesEnCurso.value?.deUsarPuntos == true) return@launch
            val result = cartViewModel.resolveScannedBarcode(barcode, lecturaUs)
            // Lo leído para una venta que ya se vació no entra en la siguiente (hz:254955fc:D1).
            val esProducto = result is ScannedBarcodeResult.ProductFound || result is ScannedBarcodeResult.WeightedProductFound
            if (esProducto && cartViewModel.cartState.value.identidadDeVenta != ventaAlEscanear) return@launch
            // D8: la misma tarjeta otra vez mientras se lee: nada cambia en pantalla, la primera lectura la aplica.
            if (result is ScannedBarcodeResult.YaSeEstaLeyendo) return@launch
            // La consulta pudo tardar (red): si mientras tanto se abrió el cobro, no se aplica (pendientes, Codex r1 #2).
            if (!entra() || com.avoqado.pos.giftcards.domain.LectorParaTarjetas.abierta.value) return@launch
            if (!disparoEntraConPanel(showCustomersSheet || showCreateProduct, result is ScannedBarcodeResult.ProductFound || result is ScannedBarcodeResult.WeightedProductFound)) return@launch
            // Una hoja abierta (la ficha cuando es hoja —teléfono o ventana angosta— y la de tallas) va encima de toda la caja:
            // lo que abra este código (la consulta de saldo y su cobro, «Crear nuevo», el peso, un aviso) quedaría DETRÁS, con su
            // «Agregar» vivo (D5/D6, Codex r1 #1 y r2). Se cierran aquí, al APLICAR el código: uno que el cobro descartó arriba no
            // cierra nada. Sólo un producto que abre la ficha la deja: cambia a él, o sigue igual si es el mismo (D3).
            val abreLaFicha = result is ScannedBarcodeResult.ProductFound && !result.product.soldByWeight && result.product.hasModifiers
            if (borraLoEscrito(fichaAMedias, isTablet, abreLaFicha)) return@launch
            // La tarjeta de un cliente leída antes de que el cajero eligiera otro no se aplica (abajo): no cierra nada (Codex r3 #1).
            val seAplica = result !is ScannedBarcodeResult.CustomerCardFound || tarjetaSigueVigente()
            if (seAplica) {
                premioTocado = null // D2 (Codex código r2 #1): lo leído manda; el aviso del premio no se queda encima ni debajo
                cartViewModel.cerrarHojas()
                if (!isTablet && !abreLaFicha) selectedProduct = null
            }
            when (result) {
                is ScannedBarcodeResult.GiftCardFound -> {
                    val venue = tarjetasViewModel.venueActual
                    val hoja = tarjetasViewModel.hoja.value
                    if (!hoja.mosaicoVisible) barcodeError = "Producto no encontrado"
                    else if (!hoja.consultar.habilitada) barcodeError = hoja.consultar.motivo
                    else if (venue != null) {
                        com.avoqado.pos.giftcards.domain.LectorParaTarjetas.abrir()
                        mostrarHojaDeTarjetas = false
                        consultaDeTarjeta = venue to result.prueba
                    }
                }
                is ScannedBarcodeResult.ProductFound ->
                    handleProductTap(
                        result.product,
                        cartViewModel,
                        { selectedProduct = it },
                        abrirCapturaDePeso,
                    )
                is ScannedBarcodeResult.WeightedProductFound -> {
                    // D7 (founder, 18-nov: «A′», tras ver cómo lo hacen Square y Lightspeed): la etiqueta del producto que se está
                    // pesando entra y la captura SIGUE abierta con «Ya entró … por su etiqueta». Sin pasos ni botones nuevos: si era
                    // la misma pieza, la cajera la cierra con la X; si era otra, toca «Agregar» como siempre.
                    if (etiquetaEsDeLaCaptura(capturaAlLeer, capturaDePeso, result.product.id)) {
                        capturaDePeso = capturaDePeso?.copy(avisoDeEtiqueta = avisoDeEtiqueta(result.product.name, result.weightKg))
                    }
                    cartViewModel.addProductByWeight(result.product, result.weightKg)
                }
                is ScannedBarcodeResult.AreaTicketsAdded ->
                    areaTicketAddedCount = result.ticketCount
                is ScannedBarcodeResult.CustomerCardFound -> if (tarjetaSigueVigente()) {
                    // 🔴 Escanear la tarjeta LIGA la venta al cliente, y eso es lo
                    // que hace que el sello suba solo al cobrar. Sin esta línea el
                    // cajero vería el nombre pero la compra no contaría para su
                    // cartilla, que es justo lo que el cliente vino a buscar.
                    val c = result.card.customer
                    if (c != null) {
                        // hz:a029cb6b:D26 (Codex r4 #1): con «Falta el motivo…» abierta, otra clienta no hereda la tarjeta de regalo elegida.
                        if (!showPaymentFlow && clienteAlEscanear != null && c.id != clienteAlEscanear) tarjetaPreseleccionada = null
                        val nombre = listOfNotNull(c.firstName, c.lastName)
                            .filter { it.isNotBlank() }
                            .joinToString(" ")
                            .ifBlank { null }
                        // hz:9520ac8a:D4 · B: con su ficha, como al elegirla en «Clientes»; sin ficha (servidor viejo o no se pudo leer),
                        // como siempre: el MISMO cliente conserva el descuento que ya se sabía.
                        val ficha = result.card.ficha
                        if (ficha != null) {
                            cartViewModel.setSelectedCustomerConSuFicha(c.id, nombre, ficha)
                        } else {
                            cartViewModel.setSelectedCustomer(c.id, nombre)
                            // Codex B r3 #4, r4 #3: su ficha no se leyó y su descuento no está puesto: que la cajera lo sepa (cada vez).
                            val yaLoTrae = cartViewModel.cartState.value.descuentoEsDelCliente
                            if (!yaLoTrae) cartViewModel.avisarFichaSinLeer(nombre)
                        }
                    }
                    scannedCustomerCard = result.card
                }
                is ScannedBarcodeResult.TarjetaDeClienteSinLeer ->
                    tarjetaSinLeer = result.motivo
                is ScannedBarcodeResult.Unknown ->
                    unknownBarcode = result.code
                is ScannedBarcodeResult.CodigoDoble ->
                    codigoDoble = result.aviso
                is ScannedBarcodeResult.Error ->
                    barcodeError = result.message
                ScannedBarcodeResult.YaSeEstaLeyendo -> Unit
            }
        }
    }
    // La cámara no trae lectura en inglés (D14): sólo la pistola.
    val manejarCodigo: (String) -> Unit = { manejarLectura(it, null) }

    // Lector de pistola (USB/Bluetooth): teclea el código y cierra con Enter. Llega por
    // `LectorHidBus` desde la Activity y entra por el MISMO camino que la cámara.
    LaunchedEffect(Unit) {
        cartViewModel.codigosEscaneados.collect { manejarLectura(it.texto, it.lecturaUs) }
    }
    // El carrito sigue a esta pantalla: un cobro restaurado (girar la tablet, volver a la pestaña) sigue abierto para él, y
    // una pantalla que vuelve SIN cobro suelta una marca vieja, para que la pistola nunca se quede ignorada para siempre.
    LaunchedEffect(showPaymentFlow, aperturaDeTarjetas) {
        if (showPaymentFlow || aperturaDeTarjetas != null) cartViewModel.abrirCobro()
        else {
            cartViewModel.cerrarCobro(paymentFlowViewModel.tomarTotalCambiado(), paymentFlowViewModel.tomarPremioTrasSalir())
            // D9: «Inscribir y cobrar» que llegó con el cobro abierto se quedó guardado; entra ahora sólo si el carrito quedó
            // vacío (el cobro terminó). Si no —cancelaron un cobro ajeno—, entra al volver a Mostrador, como siempre (Codex r7).
            if (cartViewModel.cartState.value.isEmpty) cartViewModel.consumePendingClassSeed()
        }
    }
    // D9 (Codex r5 #2): desde que el cliente sólo contesta, la sugerencia puede quedar pendiente sin cobro. Si el carrito queda
    // vacío sin cobrar (quitó todo, «Vaciar»), la venta que sigue es otra: ni se le cuenta ni se le deja de ofrecer.
    LaunchedEffect(cartState.isEmpty, showPaymentFlow) {
        if (cartState.isEmpty && !showPaymentFlow) {
            upsellViewModel.cancelPendingConversion()
            // D13 (Codex r1 #5): un carrito vacío ya no tiene a quién sugerirle: la tira de la venta anterior se cierra sin
            // registrarse (quitar todo y armar otra venta conserva la identidad del carrito).
            upsellViewModel.soltarMomento()
        }
    }
    // D13: al cambiar de venta (restaurar un carrito guardado encima) la tira de «¿Algo más?» de la anterior se cierra sin
    // registrarse: aceptarla metía el extra de A en la venta de B, y su registro podía caer en el folio de B.
    LaunchedEffect(cartState.identidadDeVenta) {
        upsellViewModel.soltarMomentoSiEsOtraVenta(cartState.identidadDeVenta)
    }

    // Barcode scanner overlay
    if (showBarcodeScanner) {
        BarreraDeAtajos()   // panel propio encima del mostrador: F12/F3 esperan
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
        ) {
            BarcodeScannerView(
                onBarcodeScanned = manejarCodigo,
                onDismiss = { showBarcodeScanner = false },
                // Aquí sí se escuchan los códigos del lector (`codigosEscaneados`, arriba): con
                // lector integrado se abre con la cámara apagada para que el botón naranja lea.
                lectorIntegrado = remember { com.avoqado.pos.pos.data.LectorIntegradoSunmi.hay() },
            )
        }
    }

    // Create product overlay
    if (showCreateProduct) {
        BarreraDeAtajos()   // panel propio encima del mostrador: F12/F3 esperan
        Box(
            modifier = Modifier
                .fillMaxSize()
                .panelEncima()
                .background(MaterialTheme.colorScheme.surface),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .sinElegirseConTab()
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClick = {},
                    ),
            )
            CreateProductView(
                productsRepository = cartViewModel.productsRepository,
                initialName = createProductInitialName,
                initialGtin = createProductInitialGtin,
                puedeCrear = { roleManager?.canCreateProducts != false },
                onProductCreated = { product ->
                    showCreateProduct = false
                    createProductInitialName = ""
                    createProductInitialGtin = ""
                    handleProductTap(product, cartViewModel, { selectedProduct = it }, abrirCapturaDePeso)
                },
                onDismiss = {
                    showCreateProduct = false
                    createProductInitialName = ""
                    createProductInitialGtin = ""
                },
            )
        }
    }

    // hz:797e1cc9:D2: el aviso del premio se abre AL TOCAR y se llena con la respuesta: mientras lee no se puede abrir otra cosa encima ni
    // cambiar la venta (Codex código r1 #1 y #2); con la X se sigue cobrando. Vive sólo mientras sea de ESA clienta, ESA venta y la venta
    // admita un premio; si no (o si se escaneó una tarjeta), se suelta.
    val premioAbierto = premioTocado?.takeIf {
        scannedCustomerCard == null && !showPaymentFlow && admitePremio &&
            tarjetaLeidaSeAplica(it.clienteId, it.venta, selectedCustomer?.id, cartState.identidadDeVenta)
    }
    LaunchedEffect(premioTocado?.clienteId, premioTocado?.venta, premioAbierto != null) {
        if (premioAbierto == null) { premioTocado = null; return@LaunchedEffect }
        val leida = cartViewModel.leerTarjetaDe(premioAbierto.clienteId)
        premioTocado = premioTocado.conLectura(premioAbierto, leida)
        // El renglón se pone al día con lo que se acaba de leer (otra caja pudo usar uno; r1 #4, r2 #2).
        if (leida is com.avoqado.pos.loyalty.data.LecturaDeTarjeta.Leida) {
            sellosViewModel.premiosLeidos(premioAbierto.clienteId, leida.tarjeta.pendingRewardsTotal ?: leida.tarjeta.rewardsToClaim.size)
        }
    }

    // Unknown barcode confirmation dialog
    // La tarjeta digital de un cliente, recién escaneada (o la que se abre al tocar su premio, D2: [premioAbierto]).
    //
    // 🔴 Se usa el MISMO `AvoqadoDialog` que los otros avisos del escáner, a propósito:
    // un componente propio para esto haría que el cajero tenga que aprender otra cosa
    // en el momento de más prisa del mostrador.
    (scannedCustomerCard ?: premioAbierto?.tarjeta(selectedCustomer?.name))?.let { tarjeta ->
        val cerrar = { scannedCustomerCard = null; premioTocado = null }
        // D2: todavía sin respuesta, o con el motivo por el que no se pudo leer.
        val leyendo = premioAbierto != null && premioAbierto.lectura == null
        val sinLeer = (premioAbierto?.lectura as? com.avoqado.pos.loyalty.data.LecturaDeTarjeta.SinLeer)?.motivo
        val cliente = tarjeta.customer
        val nombre = listOfNotNull(cliente?.firstName, cliente?.lastName)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .ifBlank { "Cliente identificado" }

        // 🔴 Con una venta a medio cobrar, su orden ya decidió el premio: no se ofrece otro.
        // Tarjeta de sellos fase 1: se ofrece el primero que aplica a la cuenta de ahora (no el primero de la lista) y nunca uno con
        // partes ilegibles; si aún no aplica ninguno, el más viejo, y se dice qué agregar.
        val puedeCambiarPremio = cartViewModel.puedeCambiarPremio()
        // Fase 2 (v17, r16 #3): con vales en el carrito ningún premio resta ni viaja: el combo no se ofrece (sólo el avance).
        val ofrecibles = if (cartState.items.any { it.locked }) {
            tarjeta.rewardsToClaim.filterNot { com.avoqado.pos.loyalty.data.esCombo(it.parts) }
        } else tarjeta.rewardsToClaim
        // Codex rumbo A r2 #8: sin uno que aplique, un «Aplicar …» por cada combo distinto (la caja no sabe cuál cabe).
        val premios = if (puedeCambiarPremio) com.avoqado.pos.loyalty.data.premiosParaOfrecer(ofrecibles, cartState.items) else emptyList()
        val premio = premios.firstOrNull()
        val premioBloqueado = tarjeta.rewardsToClaim.isNotEmpty() && !puedeCambiarPremio
        val premioIlegible = ofrecibles.isNotEmpty() && puedeCambiarPremio && premio == null
        val faltante = premio?.let { queFaltaAlPremio(it.comoPremioPorAplicar(), cartState.items, cartState.baseDelPremioCents) }
        val avance = "${tarjeta.stampsEarned} de ${tarjeta.stampsRequired} sellos"
        // D50: «esta compra le suma otro» sólo si el servidor dice que sí (ya selló hoy o los sellos están apagados: no se promete;
        // sin comprobar: sólo el avance). Y nunca en una venta que ya se cobra por partes (Codex D50 r2): esa venta ya tiene su
        // cliente y su sello es de quien la abrió, no necesariamente de quien se escanea ahora.
        // Fase 1: «no suma sello» cuando la cuenta no trae nada de lo que el negocio dijo que da sello.
        // Ronda 1, C7: con el premio que se ofrece (o el que ya está aplicado) o un descuento de la cuenta, ¿queda en $0 lo único que da
        // sello? Entonces no se promete «le suma otro»: sólo el avance.
        // Rumbo A (hz:ca384958:D3): con un combo (el que se ofrece o el aplicado) lo que regala lo sabe el SERVIDOR al cobrar: no se promete
        // sello ni se dice qué falta (eso lo dice la cotización en el carrito).
        val conCombo = premios.any { com.avoqado.pos.loyalty.data.esCombo(it.parts) } || cartState.premioEsCombo
        // hz:797e1cc9:D4: una cuenta que ya no cobra nada no suma sello, haya o no regla (SERVIDOR, D3); detalle en la función.
        val estaCompra = if (!puedeCambiarPremio) {
            ""
        } else {
            com.avoqado.pos.loyalty.data.estaCompraAlEscanear(
                tarjeta.stampThisSale, tarjeta.earnRule, cartState, premio?.comoPremioPorAplicar(), conCombo,
            )?.let { " · $it" } ?: ""
        }
        val detalle = if (leyendo) {
            "Leyendo su premio…"
        } else if (sinLeer != null) {
            sinLeer.avisoDelPremio
        } else if (premio != null) {
            // El premio se dice PRIMERO: es lo único que el cajero tiene que accionar,
            // y si va después del avance se lo salta.
            (if (premios.size > 1) "🎁 Tiene premios por cobrar: " + com.avoqado.pos.loyalty.data.unirNombres(premios.map { it.rewardLabel })
            else "🎁 Tiene un premio por cobrar: ${premio.rewardLabel}") + (faltante?.let { "\n$it" } ?: "") + "\n\n$avance$estaCompra"
        } else if (premioIlegible) {
            "🎁 Tiene un premio por cobrar, pero esta caja no lo puede leer. Avisa a soporte.\n\n$avance$estaCompra"
        } else if (premioBloqueado) {
            "Esta venta ya se está cobrando por partes: su premio no se puede cambiar.\n\n$avance"
        } else if (paymentFlowViewModel.hayAltaConComboCancelandose()) {
            // Codex r10 #1: el premio puede estar todavía en la venta que se cancela; sin esto la cajera sólo ve «Listo» y cobra completo.
            "${com.avoqado.pos.pos.data.model.AVISO_PREMIO_VOLVIENDO}\n\n$avance$estaCompra"
        } else {
            "$avance$estaCompra"
        }

        AvoqadoDialog(
            title = sinLeer?.tituloDelPremio ?: nombre,
            description = detalle,
            onDismiss = cerrar,
            // D2 (visto en la D3): mientras lee no hay botón, se cierra con la X. Un «Cancelar» quedaba donde después sale «Aplicar …», y el
            // toque que llegaba junto con la respuesta aplicaba el premio.
            actionButton = if (leyendo) null else ({
                // 🔴 Con premio, el botón principal es APLICARLO. El cajero tiene al
                // cliente enfrente y una fila detrás: si la acción que importa está
                // escondida detrás de un "Listo", no ocurre.
                //
                // No se descuenta nada aquí: la orden todavía no existe. Se marca, y el
                // servidor lo aplica al crearla — por eso el total que se cobra ya
                // viene descontado.
                if (premio != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                        premios.forEach { p ->
                            PrimaryButton(
                                text = com.avoqado.pos.loyalty.data.textoDelBotonDelPremio(p, premios),
                                onClick = {
                                    cartViewModel.setPendingStampReward(p.comoPremioPorAplicar())
                                    cerrar()
                                },
                                fullWidth = true,
                            )
                        }
                    }
                } else {
                    PrimaryButton(
                        text = if (sinLeer != null) "Entendido" else "Listo",
                        onClick = cerrar,
                        fullWidth = true,
                    )
                }
            }),
        ) {}
    }

    unknownBarcode?.let { scannedCode ->
        // hz:5fad4f26:D4: «Crear nuevo» se ofrecía a todos y el servidor rechazaba el alta de quien no tiene
        // `tpv-products:write`. Mismo candado que el mosaico «Crear producto».
        val puedeCrear = roleManager?.canCreateProducts != false
        AvoqadoDialog(
            title = "Producto no encontrado",
            description = textoDeCodigoDesconocido(scannedCode, puedeCrear),
            onDismiss = { unknownBarcode = null },
            actionButton = {
                if (puedeCrear) {
                    PrimaryButton(
                        text = botonDeCodigoDesconocido(puedeCrear = true),
                        onClick = {
                            createProductInitialGtin = scannedCode
                            unknownBarcode = null
                            showCreateProduct = true
                        },
                        fullWidth = true,
                    )
                } else {
                    PrimaryButton(text = botonDeCodigoDesconocido(puedeCrear = false), onClick = { unknownBarcode = null }, fullWidth = true)
                }
            },
        ) {}
    }

    // D53: la tarjeta digital que no se pudo leer (sin red, de otro negocio o un rechazo) dice por qué y manda a elegir al
    // cliente desde el carrito (sin red busca entre los guardados). Nunca «Crear nuevo». Sin botón que abra la lista: el aviso
    // puede llegar con otra venta u otra hoja delante y la lista quedaría ligada a esa (Codex D53 r1 #2 y #3).
    tarjetaSinLeer?.let { motivo ->
        AvoqadoDialog(
            title = motivo.titulo,
            description = motivo.aviso,
            onDismiss = { tarjetaSinLeer = null },
            actionButton = {
                PrimaryButton(text = "Entendido", onClick = { tarjetaSinLeer = null }, fullWidth = true)
            },
        ) {}
    }

    codigoDoble?.let { aviso ->
        AvoqadoDialog(
            title = "Dos productos con esta etiqueta",
            description = aviso,
            onDismiss = { codigoDoble = null },
            actionButton = { PrimaryButton(text = "Entendido", onClick = { codigoDoble = null }, fullWidth = true) },
        ) {}
    }

    barcodeError?.let { message ->
        AvoqadoDialog(
            // Sale con un vale, con la etiqueta de la báscula y con lo de una categoría desactivada (hz:d5513640:D1).
            title = "No se pudo agregar",
            description = message,
            onDismiss = { barcodeError = null },
            actionButton = {
                PrimaryButton(
                    text = "Entendido",
                    onClick = { barcodeError = null },
                    fullWidth = true,
                )
            },
        ) {}
    }

    areaTicketAddedCount?.let { count ->
        AvoqadoSuccessToast(
            message = "¡Vale agregado!",
            subtitle = "$count ${if (count == 1) "vale" else "vales"} en esta venta",
            onDismiss = { areaTicketAddedCount = null },
        )
    }

    // Producto agotado agregado a la venta: aviso ámbar, nunca bloqueo — el
    // stock quedará en negativo como señal de descuadre (Square-parity).
    val stockWarning by cartViewModel.stockWarning.collectAsState()
    stockWarning?.let { aviso ->
        AvoqadoWarningToast(
            message = "Producto sin existencias",
            subtitle = aviso,
            onDismiss = cartViewModel::consumeStockWarning,
            pasajero = true,   // sale por la pistola: el siguiente disparo entra (hz:bddf63f4:D1)
        )
    }

    // Vales (D5 y rediseño r7): por qué no se dejó algo, o qué hacer para cobrar el saldo.
    val avisoDeVales by cartViewModel.avisoDeVales.collectAsState()
    avisoDeVales?.takeIf { cartState.valesVencidos == null }?.let { aviso -> // de uno en uno: el que se quita solo espera a «Entendido»
        AvoqadoWarningToast(
            message = com.avoqado.pos.pos.presentation.cart.tituloDelAviso(aviso),
            subtitle = aviso,
            durationMs = 6000L,
            onDismiss = cartViewModel::consumeAvisoDeVales,
        )
    }

    // hz:4683c57c:D1: sale solo, también encima del cobro abierto, y sólo lo quita «Entendido»: un toque que ya iba a «Cobrar» lo cerraba sin leer.
    val avisosEsperan by com.avoqado.pos.bloqueo.PantallaDelPos.avisosEsperan.collectAsState()
    cartState.valesVencidos?.takeUnless { avisosEsperan }?.let { aviso ->
        AvoqadoWarningToast(
            message = "Salieron los vales de la cuenta",
            subtitle = aviso,
            primaryLabel = "Entendido",
            onPrimary = cartViewModel::consumeValesVencidos,
            onDismiss = cartViewModel::consumeValesVencidos,
            onCerrarSinResolver = {},
            dejaBloquear = true,
        )
    }

    // D2: el descuento del cliente se quitó por otro, o el cobro se frenó sin permiso ni PIN suficiente (texto del 403).
    // D6: o un descuento de cuenta no se pudo poner sin «Aplicar descuentos» (sin red o con el PIN apagado).
    val avisoDeDescuento by cartViewModel.avisoDeDescuento.collectAsState()
    avisoDeDescuento?.let { aviso ->
        AvoqadoWarningToast(
            // hz:427d8cf9:D4: ese aviso también sale al cambiar un precio o dar una cortesía.
            message = if (aviso == com.avoqado.pos.pos.presentation.cart.PRECIO_CON_PARTE_COBRADA) "Venta a medio cobrar" else "Descuento",
            subtitle = aviso,
            durationMs = 6000L,
            onDismiss = cartViewModel::consumeAvisoDeDescuento,
        )
    }

    // D13 (IVA por producto, plan 7a): un carrito guardado que sumaba impuesto aparte se restauró sin él. Aviso ámbar, nunca bloqueo.
    val avisoDelCarrito by cartViewModel.avisoDelCarrito.collectAsState()
    avisoDelCarrito?.let { aviso ->
        AvoqadoWarningToast(
            message = "Impuesto aparte retirado",
            subtitle = aviso,
            onDismiss = cartViewModel::consumeAvisoDelCarrito,
        )
    }

    // 🔴 Dinero de una venta ANTERIOR: no es una celebración, es algo que el cajero tiene que
    // atender (buscar esa venta, dar el recibo). Por eso NO usa el toast verde de palomita —
    // se queda hasta que lo descarte a conciencia.
    previousChargeNotice?.let { message ->
        AvoqadoDialog(
            title = "Cobro anterior",
            description = com.avoqado.pos.payment.domain.CancelacionDeCobro.avisoDeCobroAnterior(message),
            // Ronda 2 (founder): cerrarlo con la X también lo reconoce — nunca un lazo que exija «Entendido» para cobrar.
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

    // 🔴 DINERO. El cobro de vales se detuvo sin cobrar: el carrito no traía los vales del servidor. El carrito toma los de la
    // sesión y se le dice al cajero que revise el total (ver `PaymentFlowViewModel.valesNoCoinciden`).
    val valesNoCoincidian by paymentFlowViewModel.valesNoCoincidian.collectAsState()
    if (valesNoCoincidian) {
        LaunchedEffect(Unit) { cartViewModel.traerValesDeLaSesion() }
        AvoqadoDialog(
            title = "Los vales cambiaron",
            description = "No se cobró nada: el carrito no traía los mismos vales que el servidor. Ya se actualizó; revisa el total y vuelve a cobrar.",
            onDismiss = { paymentFlowViewModel.reconocerValesNoCoincidian() },
            actionButton = {
                PrimaryButton(
                    text = "Entendido",
                    onClick = { paymentFlowViewModel.reconocerValesNoCoincidian() },
                    fullWidth = true,
                )
            },
        ) {}
    }

    // 🔴 DINERO (hz:bdd815fd:D4). El cobro con tarjeta de los vales se detuvo sin cobrar: la cuenta cambió mientras se cobraba. Ya con
    // el cobro cerrado, el carrito queda en «Saldo pendiente» por lo que de verdad falta (ver `PaymentFlowViewModel.salirPorCuentaCambiada`)
    // y el aviso lo dice. Si el carrito ya es otra venta, no se toca: el aviso fijo «Cobrar saldo» la ofrece.
    val cuentaDeValesCambio by paymentFlowViewModel.cuentaDeValesCambio.collectAsState()
    cuentaDeValesCambio?.let { aviso ->
        var carritoAlDia by remember(aviso) { mutableStateOf<Boolean?>(null) }
        LaunchedEffect(aviso, showPaymentFlow) {
            if (!showPaymentFlow && carritoAlDia == null) {
                carritoAlDia = aviso.conAbono && !aviso.pagada &&
                    cartViewModel.ponerSaldoTrasCuentaCambiada(aviso.orderId, aviso.saldoCents, aviso.venta)
            }
        }
        carritoAlDia?.let { alDia ->
            AvoqadoDialog(
                title = "La cuenta cambió",
                description = com.avoqado.pos.payment.presentation.textoDeCuentaCambiada(aviso, carritoAlDia = alDia),
                onDismiss = { paymentFlowViewModel.reconocerCuentaDeValesCambio() },
                actionButton = {
                    PrimaryButton(
                        text = "Entendido",
                        onClick = { paymentFlowViewModel.reconocerCuentaDeValesCambio() },
                        fullWidth = true,
                    )
                },
            ) {}
        }
    }

    // 🔴 LA COMANDA QUE NO SALIÓ, fuera del cobro.
    //
    // El aviso vivía SÓLO dentro de `PaymentFlowScreen`, y el cajero cierra esa pantalla en
    // cuanto entrega el cambio — mucho antes de que el reintento se rinda (hasta ~1 minuto).
    // O sea que en el caso NORMAL el fallo llegaba a una pantalla que ya nadie tenía enfrente,
    // y el mostrador seguía sin saber que la cocina no recibió el pedido: exactamente el bug de
    // Testarudo, conservado por el propio arreglo (P1 #6 de la auditoría de Codex, 2026-09-07).
    //
    // Es el MISMO ViewModel que el del cobro (los dos cuelgan del mismo owner de navegación),
    // así que no hay estado duplicado: es el mismo aviso, visible donde el cajero está.
    if (!showPaymentFlow) com.avoqado.pos.printing.presentation.AvisoDeComandaPendiente(paymentFlowViewModel.avisosDeComanda)

    // 🔴 El cliente PAGÓ su membresía y el paquete no se le entregó. La entrega
    // quedó encolada y se reintenta sola, pero eso no basta: si el motivo es
    // permanente (un 403 de permiso, p. ej.) la cola reintenta para siempre sin
    // éxito, y sin este aviso NADIE en el mostrador se entera de que hay dinero
    // cobrado sin su contraparte. Mismo trato que el cobro anterior resuelto: se
    // acusa de recibo, no se desvanece como un toast. Y espera a que cierre el
    // cobro para no secuestrarle al cliente la propina/el recibo.
    if (membresiasSinEntregar > 0 && !showPaymentFlow) {
        val varias = membresiasSinEntregar > 1
        // 🔴 Sin red es un estado normal: se dice sin alarma y se resuelve solo. Sólo un rechazo pide a una persona.
        AvoqadoDialog(
            title = when {
                entregaSoloEsperaRed -> if (varias) "Paquetes por entregar" else "Paquete por entregar"
                varias -> "Membresías pendientes de entregar"
                else -> "Membresía pendiente de entregar"
            },
            description = when {
                entregaSoloEsperaRed && varias -> "Sin conexión con Avoqado: el cobro ya quedó y los $membresiasSinEntregar paquetes se entregan solos al volver."
                entregaSoloEsperaRed -> "Sin conexión con Avoqado: el cobro ya quedó y el paquete se entrega solo al volver."
                varias -> "El cobro sí se hizo, pero el servidor no aceptó entregar los $membresiasSinEntregar paquetes. " +
                    "Quedaron en «Operaciones por revisar». Avísale a un encargado."
                else -> "El cobro sí se hizo, pero el servidor no aceptó entregar el paquete. " +
                    "Quedó en «Operaciones por revisar». Avísale a un encargado."
            },
            onDismiss = { creditsViewModel.clearUndeliveredGrants() },
            actionButton = {
                PrimaryButton(
                    text = "Entendido",
                    onClick = { creditsViewModel.clearUndeliveredGrants() },
                    fullWidth = true,
                )
            },
        ) {}
    }

    areaOperationsState.message?.let { message ->
        AvoqadoSuccessToast(
            message = message,
            onDismiss = areaTicketOperations::dismissMessage,
        )
    }

    areaOperationsState.checkoutBlockingError?.let { message ->
        AvoqadoDialog(
            title = "Vale por área",
            description = message,
            onDismiss = areaTicketOperations::dismissFeedback,
            actionButton = {
                PrimaryButton(
                    text = "Entendido",
                    onClick = areaTicketOperations::dismissFeedback,
                    fullWidth = true,
                )
            },
        ) {}
    }

    // 🔴 D5: el vale que se pidió antes de que la app se cerrara y nunca se confirmó. Fuera del carrito: no lo llena ni lo vacía.
    // Se ve aunque haya un error (lo lleva adentro) y aunque no haya configuración de vales (sin red; Codex r3 #3).
    if (areaOperationsState.valeSinConfirmarVisible) {
        AvoqadoDialog(
            title = "Vale sin confirmar",
            description = listOfNotNull(areaTicketOperations.avisoDeValeSinConfirmar(), areaOperationsState.error).joinToString("\n\n"),
            onDismiss = {
                if (!areaOperationsState.submitting) areaTicketOperations.ocultarValeSinConfirmar()
            },
            actionButton = {
                PrimaryButton(
                    text = if (areaOperationsState.submitting) "Recuperando…" else "Recuperar",
                    onClick = {
                        // D9 (Codex r1 #4): con el cobro abierto no se emite ni se recupera; se avisa y queda para después.
                        if (!cartViewModel.avisarSiElCobroEstaAbierto()) {
                            areaTicketOperations.recuperarValeSinConfirmar { intento -> cartViewModel.alRecuperarVale(intento) }
                        }
                    },
                    enabled = !areaOperationsState.submitting,
                    fullWidth = true,
                )
            },
        ) {
            TextButton(
                onClick = areaTicketOperations::descartarValeSinConfirmar,
                enabled = !areaOperationsState.submitting,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Descartar") }
        }
    }

    val valePorReimprimir = areaOperationsState.pendingReprintCode
    if (areaOperationsState.error == null && valePorReimprimir != null) {
        AvoqadoDialog(
            title = "Vale pendiente de impresión",
            description = valePendienteDeImpresionMessage(valePorReimprimir),
            onDismiss = {
                if (!areaOperationsState.submitting && !areaOperationsState.preparingPdf) {
                    areaTicketOperations.dismissPendingReprint()
                }
            },
            actionButton = {
                PrimaryButton(
                    text = when {
                        areaOperationsState.reimprimiendo -> "Reimprimiendo…"
                        areaOperationsState.submitting -> "Imprimiendo…" // el original va saliendo
                        else -> "Reimprimir"
                    },
                    onClick = {
                        areaTicketOperations.reprintPending { ventaQueEmitio ->
                            // J7: la emisión ya terminó la venta del vale; reimprimirlo nunca vacía otra venta en pantalla.
                            cartViewModel.finalizarVentaSiEs(ventaQueEmitio)
                        }
                    },
                    enabled = !areaOperationsState.submitting && !areaOperationsState.preparingPdf,
                    fullWidth = true,
                )
            },
        ) {
            // WINDOWS no sabe hacer el PDF (hz:2790c379:D10): sin botón, queda «Reimprimir».
            if (PDF_DEL_VALE_DISPONIBLE) {
                PrimaryButton(
                    text = if (areaOperationsState.preparingPdf) {
                        "Preparando PDF…"
                    } else {
                        "Guardar PDF y continuar"
                    },
                    onClick = areaTicketOperations::preparePendingPdf,
                    enabled = !areaOperationsState.submitting && !areaOperationsState.preparingPdf,
                    fullWidth = true,
                )
            }
        }
    }

    // Payment flow overlay (full screen, matching iOS fullScreenCover)
    if (showPaymentFlow) {
        val paymentCart = paymentCartSnapshot ?: cartState.paymentSnapshot()
        // 🔴 DINERO. La orden que esta venta ya tiene abierta de una parte anterior.
        // Sale del CARRITO —que sobrevive a que se recree la Activity, cosa que un
        // `remember` no hace— y el `remember` la CONGELA mientras el cobro está
        // abierto: al rotar, la composición es nueva y vuelve a leer del ViewModel.
        //
        // Congelarla hace LOCAL un invariante que si no es global: hoy funciona
        // porque toda escritura al valor va acompañada de una transición de
        // `showPaymentFlow`, pero `releaseChargingOrder()` es público y
        // `TableOrderScreen` ya monta su propio `PaymentFlowScreen`. El día que
        // otra pantalla lo toque con el cobro abierto, esto lo absorbe en vez de
        // reiniciar el flujo encima del recibo.
        val resumeOrderId = remember(showPaymentFlow) { cartViewModel.chargingAgainstOrderId }
        // 🔴 DINERO. El cliente del cobro se CONGELA igual que la orden de arriba, y
        // por una razón que ya costó un P0: `preselectedCustomerId` es LLAVE del
        // `LaunchedEffect` de `PaymentFlowScreen`. Al cerrarse la venta se suelta al
        // cliente (`aplicarCobroConfirmado`), el flujo emite, esta pantalla recompone,
        // la llave pasa de "cust_x" a null y el efecto **se relanza**: `startPaymentFlow`
        // borra recibo, `paymentId` y `createdOrderId`, y deja al cajero frente a un
        // cobro armado por el importe completo ENCIMA del recibo — con la orden en
        // null, tocar un método creaba una SEGUNDA orden. Doble cobro.
        //
        // Congelarlo lo cierra de raíz: mientras el cobro está abierto el valor no se
        // mueve. La llave es `showPaymentFlow`, así que al recrearse la Activity la
        // composición es nueva y lo RELEE del carrito — conserva intacta la
        // supervivencia a la rotación, que es el punto de todo este trabajo.
        //
        // El encabezado del carrito NO usa esto: sigue leyendo el flujo vivo, así que
        // vuelve a "Agregar cliente" en cuanto la venta cierra.
        //
        // 🔴🔴 NO LO "SIMPLIFIQUES" A LEER EL FLUJO VIVO. Esto NO TIENE TEST — vive en
        // un Composable y lo único que lo protege es este comentario. Si alguien
        // cambia esta línea por `selectedCustomer` (el flujo), **nada truena**: la
        // suite pasa verde, el APK compila, y el bug vuelve entero — recibo
        // irrecuperable y un cobro cobrable encima de una venta ya pagada. Se descubre
        // en el mostrador, con un cliente enfrente.
        val clienteDelCobro = remember(showPaymentFlow) { cartViewModel.selectedCustomer.value }
        // Con el cobro abierto «Atrás» no hace nada: sin esto cerraba la categoría escondida debajo (hz:94a235df:D5).
        BackHandler {}
        CapaDelCobro()
        Box(
            modifier = Modifier
                .fillMaxSize()
                .testTag("cobro-abierto")
                .background(MaterialTheme.colorScheme.surface),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .sinElegirseConTab()
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClick = {},
                    ),
            )
            PaymentFlowScreen(
                cartState = paymentCart,
                ventaViva = { cartViewModel.cartState.value }, fotoDeLaVenta = cartViewModel::fotoDeLaVenta,
                vaciarVenta = cartViewModel::vaciarDesdeElCobro,
                restaurarVenta = { foto -> if (cartViewModel.restaurarFotoDelCobro(foto)) cartViewModel.getCartForPayment() else null },
                registrarRecuperacionDeFoto = cartViewModel::observarRestauracionDeFoto,
                alRestaurarSnapshot = { paymentCartSnapshot = it.paymentSnapshot() },
                alFrenarPorDescuentoDelCliente = cartViewModel::releerAvisoDelDescuento,
                pruebaPreseleccionada = tarjetaPreseleccionada,
                onCuentaConSaldo = { id ->
                    showPaymentFlow = false; cartViewModel.cerrarCobro(paymentFlowViewModel.tomarTotalCambiado(), paymentFlowViewModel.tomarPremioTrasSalir()); paymentCartSnapshot = null
                    cartViewModel.releaseChargingOrder(); pendingSplitConfig = SplitConfig(); tarjetaPreseleccionada = null
                    cuentaConSaldoVisible = id
                },
                alSaltarReciboDeSaldo = { cobro -> ordenDelAbono = cobro.orderId; externalIdDelAbono = cobro.externalIdDeLaCuenta; avisoDelAbono = cobro.avisoTrasElAbono() },
                onCreacionIncierta = cartViewModel::marcarCreacionIncierta,
                onIntentoConTarjeta = cartViewModel::marcarIntentoConTarjeta,
                onCreacionResuelta = cartViewModel::limpiarCreacionIncierta,
                // El cliente del encabezado del carrito se lleva al cobro: la
                // orden nace con `customerId` y la pantalla de recibo ya lo
                // muestra puesto en vez de pedirlo de nuevo.
                //
                // 🔴 Éste es el id que TERMINA EN LA ORDEN, y sale del valor
                // CONGELADO de arriba (`clienteDelCobro`), no del flujo vivo:
                // es llave de un `LaunchedEffect`, así que moverlo a media venta
                // reinicia el cobro encima del recibo. Ver el comentario de
                // `clienteDelCobro`.
                preselectedCustomerId = clienteDelCobro?.id,
                preselectedCustomerName = clienteDelCobro?.name,
                onPaymentCommitted = { completion ->
                    if (completion.conSaldo) {
                        cuentaConSaldoPendiente = completion.orderId?.takeIf { completion.remainingBalanceCents > 0 }
                        // hz:86fd7984:D1: pagada completa con saldo, la venta sugerida también cuenta; un abono todavía no.
                        if (completion.remainingBalanceCents == 0) completion.orderId?.let { upsellViewModel.onOrderPaid(it) }
                        return@PaymentFlowScreen
                    }
                    // 🔴 DINERO. Quedó saldo ⇒ la venta SIGUE VIVA contra la MISMA
                    // orden, y la parte que falta se cobra ahí. Antes esto se
                    // perdía: el carrito se sustituía por "Saldo pendiente" y la
                    // parte 2 nacía sin orden, partiendo la venta en dos y dejando
                    // la primera PARTIAL para siempre — con el stock sin descontar.
                    //
                    // En mesa NO: ese camino ya re-siembra su orden desde la sesión
                    // (`TableSession` en PAYING) y funciona; es el modelo a igualar.
                    // Y manda de quién era ESTE cobro, no si hay una mesa cobrándose ahora (hz:f240839f:D15): la de otra cuenta, pegada, le quitaba
                    // su orden a esta venta y el resto salía como venta aparte.
                    val ordenQueSigueViva = completion.orderId
                        ?.takeIf { !paymentFlowViewModel.cobroDeMesa && completion.remainingBalanceCents > 0 }
                    // 🔴 DINERO. Las tres ramas —y la decisión de si la venta
                    // terminó, que es la que suelta al cliente— viven en el
                    // `CartViewModel`: es lógica de negocio, y aquí arriba no había
                    // forma de probarla. Ver `aplicarCobroConfirmado`.
                    val cobro = cartViewModel.aplicarCobroConfirmado(
                        splitType = completion.splitType,
                        paidItemIds = completion.paidItemIds,
                        remainingBalanceCents = completion.remainingBalanceCents,
                        premioConfirmadoCents = completion.premioConfirmadoCents,
                        carritoGuardadoDelCobro = completion.carritoGuardadoDelCobro,
                        identidadDeVentaDelCobro = completion.identidadDeVenta,
                        cobrosConTarjeta = completion.cobrosConTarjeta,
                        // El carrito de la caja queda con el precio de la orden (y su descuento de cuenta como quedó en ella).
                        cambiosDePrecio = completion.cambiosDePrecio,
                        descuentoDeCuentaCongelado = completion.descuentoDeCuentaCongelado,
                        saldoDelServidor = completion.saldoDelServidor,
                        personasQueFaltan = completion.personasQueFaltan,
                        comandaMandada = completion.comandaMandada,
                    )
                    if (!cobro.aplicadoAlCarritoActual) return@PaymentFlowScreen
                    when (cobro.rama) {
                        CartViewModel.RamaCobro.RENGLONES_PAGADOS -> Unit
                        CartViewModel.RamaCobro.QUEDA_SALDO -> {
                            // TABLE_SERVICE (PAYING): the session's charge target
                            // becomes the remainder so a re-entry never re-seeds
                            // the original (already partially paid) total.
                            if (paymentFlowViewModel.cobroDeMesa) {
                                tablesViewModel.updateTableSessionRemaining(completion.remainingBalanceCents)
                            }
                        }
                        CartViewModel.RamaCobro.PAGO_COMPLETO -> {
                            // Full payment — grant any captured membership credits.
                            // Consumir = entregar y limpiar en el mismo acto, para
                            // que un segundo commit no las otorgue por duplicado.
                            // Va DESPUÉS de tocar el carrito sin problema: el grant
                            // está congelado en el ViewModel con su propio cliente.
                            cartViewModel.consumePendingPackGrant()?.venta?.let(creditsViewModel::entregarCobradas)
                            // TABLE_SERVICE (PAYING): the table's order was just
                            // fully paid through the normal flow — release it.
                            if (paymentFlowViewModel.cobroDeMesa) {
                                tablesViewModel.finishTableAfterPayment(cobroEnCola = completion.parteEnCola != null)
                            }
                        }
                    }
                    // 🔴 Va DESPUÉS del `when`, nunca antes: las tres ramas tocan el
                    // carrito (`clearCart` incluido, que borra el vínculo a propósito)
                    // y el marcado tiene que fotografiar el carrito ya en su forma
                    // final. Con `null` cierra la venta: el cobro completo no deja
                    // nada vivo y el siguiente arranca su propia orden.
                    cartViewModel.markPendingSplitOrder(ordenQueSigueViva)
                    // 🔴 DINERO (D1, 26-oct). Esta parte quedó en la cola sin red y queda saldo: el resto espera a que SUBA y
                    // se cobra contra la orden que le dé el servidor (una sola venta). Aunque ya hubiera orden (falló sólo el
                    // pago, Codex r2 #3): mientras su dinero no suba, el saldo del servidor no lo cuenta. Mesas: su sesión.
                    completion.parteEnCola
                        ?.takeIf { !paymentFlowViewModel.cobroDeMesa && completion.remainingBalanceCents > 0 }
                        ?.let(cartViewModel::esperarParteEnCola)
                    // Upsell: el momento terminó en venta PAGADA. Sólo aquí, en el
                    // éxito real — una impresión sin esto aporta $0 al reporte, y
                    // marcarla antes contaría como venta algo que se canceló.
                    completion.orderId?.let { upsellViewModel.onOrderPaid(it) }
                },
                onDone = {
                    cuentaConSaldoVisible = cuentaConSaldoPendiente; cuentaConSaldoPendiente = null; tarjetaPreseleccionada = null
                    showPaymentFlow = false
                    cartViewModel.cerrarCobro(paymentFlowViewModel.tomarTotalCambiado(), paymentFlowViewModel.tomarPremioTrasSalir())
                    paymentCartSnapshot = null
                    // Se congela al abrir el cobro y se suelta al cerrarlo: el
                    // próximo lo vuelve a resolver contra el carrito de entonces,
                    // nunca contra el de la venta que acaba de cerrarse.
                    cartViewModel.releaseChargingOrder()
                    pendingSplitConfig = SplitConfig()
                    // El "Gracias" del cliente vuelve al logo del negocio (o al
                    // carrito si quedó saldo) en cuanto se cierra el pago.
                    cartViewModel.refreshCustomerDisplay()
                },
                onCancel = {
                    tarjetaPreseleccionada = null
                    showPaymentFlow = false
                    cartViewModel.cerrarCobro(paymentFlowViewModel.tomarTotalCambiado(), paymentFlowViewModel.tomarPremioTrasSalir())
                    // D9: la orden de este cobro se anuló sin cobrarse y ya gastó el PIN del gerente: el siguiente «Cobrar» pide otro.
                    paymentFlowViewModel.pinDeCuentaGastado()?.let(cartViewModel::soltarPinDeCuentaGastado)
                    paymentCartSnapshot = null
                    // Se congela al abrir el cobro y se suelta al cerrarlo: el
                    // próximo lo vuelve a resolver contra el carrito de entonces,
                    // nunca contra el de la venta que acaba de cerrarse.
                    cartViewModel.releaseChargingOrder()
                    pendingSplitConfig = SplitConfig()
                    // El cobro se canceló: la impresión se queda SIN convertir (aporta
                    // $0 y no cuenta para el promedio). Lo aceptado sigue en el carrito,
                    // que es lo correcto — el cliente lo pidió; lo que no ocurrió es la venta.
                    upsellViewModel.cancelPendingConversion()
                    cartViewModel.refreshCustomerDisplay()
                },
                // «Dividir importe» también en tienda (founder, 26-oct: IQ cobró dos tarjetas como dos
                // cobros manuales porque en Cobrar no lo encontró; sólo estaba en el «⋯» del carrito).
                // Como Square («Split Amount» en la pantalla de cobro). Sólo existe en «Elegir método»,
                // donde no hay cobro en vuelo: se suelta el cobro como la X y se abre la MISMA hoja del
                // «⋯», con su mismo guard de membresías. El upsell se suelta como en la X (Codex r1 #1):
                // su conversión no sabe de qué venta es, y si el cajero cierra la hoja y cobra otra venta
                // se la llevaría ésa. Costo: un upsell cobrado en partes no cuenta como convertido.
                onSplitImporte = onSplitImporte@{ _, _ ->
                    // Fase 2 (r15 nota): con un combo no se divide; el cobro no se cierra.
                    if (paymentFlowViewModel.motivoSinDividir() != null) return@onSplitImporte false
                    // D1 (founder «B»): sin conexión no se divide; el cobro sigue abierto para cobrar todo junto.
                    if (!paymentFlowViewModel.cobroDeMesa && cartViewModel.detenerDividirSinConexion()) return@onSplitImporte false
                    showPaymentFlow = false
                    cartViewModel.cerrarCobro(paymentFlowViewModel.tomarTotalCambiado(), paymentFlowViewModel.tomarPremioTrasSalir())
                    paymentCartSnapshot = null
                    cartViewModel.releaseChargingOrder()
                    pendingSplitConfig = SplitConfig()
                    upsellViewModel.cancelPendingConversion()
                    cartViewModel.refreshCustomerDisplay()
                    if (cartViewModel.hasCreditPack) showPackNoSplitAlert = true
                    else showSplitPayment = true
                    true
                },
                // Se resolvió un cobro que había quedado de OTRA venta: el flujo se cierra y
                // el cajero vuelve a su carrito intacto. El aviso lo pinta ESTA pantalla,
                // que es la que se queda — antes lo mostraba la que se iba, y se desvanecía
                // mientras ya le pedían la calificación de la venta siguiente.
                onPreviousChargeResolved = { message ->
                    showPaymentFlow = false
                    cartViewModel.cerrarCobro(paymentFlowViewModel.tomarTotalCambiado(), paymentFlowViewModel.tomarPremioTrasSalir())
                    paymentCartSnapshot = null
                    // Se congela al abrir el cobro y se suelta al cerrarlo: el
                    // próximo lo vuelve a resolver contra el carrito de entonces,
                    // nunca contra el de la venta que acaba de cerrarse.
                    cartViewModel.releaseChargingOrder()
                    pendingSplitConfig = SplitConfig()
                    upsellViewModel.cancelPendingConversion()
                    cartViewModel.refreshCustomerDisplay()
                    previousChargeNotice = message
                },
                splitConfig = pendingSplitConfig,
                resumeOrderId = resumeOrderId,
            )
        }
    }

    // D9: lo que la cajera tocó con el cobro abierto no entró a la venta. Es otra ventana, así que se ve ENCIMA del cobro.
    val avisoDelCobroAbierto by cartViewModel.avisoDelCobroAbierto.collectAsState()
    avisoDelCobroAbierto?.let { aviso ->
        AvoqadoWarningToast(message = "No entró a la venta", subtitle = aviso, onDismiss = cartViewModel::consumeAvisoDelCobroAbierto)
    }

    // ── Upsell "¿Algo más?" — la tira del cajero ──────────────────────────────
    // Se pinta ENCIMA, anclada abajo: el cobro es el acto principal y esto no
    // puede secuestrar la pantalla. Sale sola cuando el momento se resuelve.
    // WINDOWS (hz:24d26862:D7): con un panel abierto espera a que se cierre; encima, tapaba sus botones y Enter oprimía uno que no se veía.
    val tiraAbierta = remember(upsellMoment?.impressionId) { mutableStateOf(true) }
    upsellMoment?.takeUnless { hayCapaEncima() }?.let { moment ->
        Box(modifier = Modifier.fillMaxSize().tiraEncima(), contentAlignment = Alignment.BottomCenter) {
            com.avoqado.pos.pos.presentation.upsell.UpsellCashierStrip(
                cards = moment.cards,
                selected = moment.selected,
                onToggle = { upsellViewModel.toggle(it) },
                onSkip = { resolveUpsell(accept = false) },
                onConfirm = { resolveUpsell(accept = true) },
                abierta = tiraAbierta,
            )
        }
    }

    // El cliente resuelve desde SU pantalla con exactamente las mismas acciones.
    // Registrarlo una vez y no por momento: son las mismas dos funciones siempre.
    LaunchedEffect(Unit) {
        upsellViewModel.bindCustomerActions(
            onConfirm = { resolveUpsell(accept = true, desdeElCliente = true) },
            onDismiss = { resolveUpsell(accept = false, desdeElCliente = true) },
        )
    }

    // Split payment sheet
    if (showSplitPayment && !cartState.isEmpty) {
        SplitPaymentSheet(
            totalCents = cartState.totalCents,
            items = cartState.items,
            // Con UN SOLO renglón, "Por producto" no reparte nada: seleccionarlo es
            // cobrar todo (da igual la cantidad — una línea es una sola casilla).
            // Se oculta, pero dividir SÍ se ofrece: "Partes iguales" y "Monto
            // personalizado" funcionan con un artículo. Espejo de iOS
            // (`allowPerProduct`), que exigía >1 renglón para ofrecer dividir
            // siquiera — corregido el mismo día.
            allowByProduct = cartState.items.none { it.locked } && cartState.items.size > 1,
            porProductoApagado = cartState.razonSinPorProducto,
            personasQueFaltan = cartState.personasQueFaltan,
            onDismiss = { showSplitPayment = false },
            onConfirm = { splitConfig ->
                showSplitPayment = false
                // D9: si otro abrió el cobro con la hoja abierta (el «No, gracias» del cliente), su división no cambia: se avisa.
                if (!cartViewModel.avisarSiElCobroEstaAbierto()) {
                    pendingSplitConfig = splitConfig
                    proceedToPayment()   // ahí se suelta la sugerencia de un cobro dividido
                }
            },
        )
    }

    // Save cart success toast
    if (showSavedSnackbar) {
        AvoqadoSuccessToast(
            message = "¡Carrito guardado!",
            onDismiss = { showSavedSnackbar = false },
        )
    }

    // D7 (hz:ca384958:D7): el SERVIDOR revisó el total de la venta con premio y el carrito ya tomó lo nuevo.
    val avisoDelTotal by cartViewModel.avisoDelTotal.collectAsState()
    avisoDelTotal?.let { aviso ->
        AvoqadoWarningToast(
            message = "Revisa el total",
            subtitle = aviso,
            onDismiss = { cartViewModel.descartarAvisoDelTotal() },
            secondaryLabel = "Entendido",
        )
    }

    // 🔴 El premio no quedó como lo anunció el carrito: se dice ANTES de celebrar la venta diferida.
    val avisoDelPremioDiferido by cartViewModel.avisoDelPremio.collectAsState()
    avisoDelPremioDiferido?.let { aviso ->
        AvoqadoWarningToast(
            message = "Revisa el premio",
            subtitle = aviso,
            onDismiss = { cartViewModel.descartarAvisoDelPremio() },
            secondaryLabel = "Entendido",
        )
    }

    // D39 v3 «C»: la cuenta que dejó el atajo se abre ENCIMA de Cobrar (sin saltar a Pedidos). Otra sesión o sucursal la olvida; salir de
    // Cobrar también, y una cuenta que se termina de crear con Cobrar ya desmontado no se abre al volver (Codex v3 #3).
    LaunchedEffect(cuentaDelAtajo) { if (cuentaDelAtajo != null) cartViewModel.cuentaDelAtajoDeEstaSesion() }
    // Codex v3-r2 #4: girar la pantalla recrea la Activity, no es salir de Cobrar: la ventana (y su cobro abierto) se queda.
    val actividad = LocalContext.current as? android.app.Activity
    androidx.compose.runtime.DisposableEffect(Unit) {
        cartViewModel.cobrarSeMonto()
        onDispose { if (actividad?.isChangingConfigurations != true) cartViewModel.cobrarSeDesmonto() else cartViewModel.cobrarSeGira() }
    }
    cuentaDelAtajo?.let { s ->
        CuentaDelAtajo(s.orderId, s.cliente, s.numero, s.cobrada, onCobrada = { cartViewModel.cuentaDelAtajoCobrada(s.orderId) },
            cobroIniciado = s.cobroIniciado, onCobroIniciado = { cartViewModel.cuentaDelAtajoConCobroIniciado(s.orderId) }, onCerrar = { aviso ->
            cartViewModel.cerrarCuentaDelAtajo()
            if (aviso != null) payLaterAviso = aviso
        })
    }

    if (showUsarPuntos) UsarPuntosModal(
        cartViewModel = cartViewModel,
        error = errorUsarPuntos,
        // Como «Pagar después» (f998c8): un descuento sin motivo lo pide antes de mandar la cuenta (Codex r2 #8).
        onContinuar = {
            errorUsarPuntos = null
            // Codex r3 R3: el cliente que la cajera vio al tocar «Continuar» viaja con el envío; si el lector lo cambia mientras elige
            // el motivo, la cuenta no se crea a nombre del nuevo.
            val confirmado = cartViewModel.selectedCustomer.value?.id
            if (!faltaMotivo { cartViewModel.usarPuntos(confirmado) }) cartViewModel.usarPuntos(confirmado)
        },
        onDismiss = { showUsarPuntos = false },
    )

    if (showPayLaterSuccessToast && avisoDelPremioDiferido == null) {
        AvoqadoSuccessToast(
            message = "¡Venta enviada a pagar después!",
            onDismiss = { showPayLaterSuccessToast = false },
        )
    }

    payLaterAviso?.let { aviso ->
        AvoqadoWarningToast(
            message = "Pagar después",
            subtitle = aviso,
            onDismiss = { payLaterAviso = null },
            secondaryLabel = "Entendido",
        )
    }

    // Customers sheet (full screen overlay matching iOS)
    if (showCustomersSheet) {
        val cerrarClientes: () -> Unit = {
            showCustomersSheet = false
            showCreateCustomer = false
            customerSelectionContext = CustomerSelectionContext.GENERAL
        }
        // Panel propio encima del mostrador: F12/F3 esperan. Esc cierra la lista, nunca el alta a medio llenar.
        HojaConAtajo(Key.Escape, activo = !showCreateCustomer, accion = cerrarClientes)
        // «Atrás» hace lo que la ✕ de cada pantalla: sin esto mandaba el POS al fondo (hz:94a235df:D2).
        BackHandler { if (showCreateCustomer) showCreateCustomer = false else cerrarClientes() }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .panelEncima(lugar = 2)
                .background(MaterialTheme.colorScheme.surface),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .sinElegirseConTab()
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClick = {},
                    ),
            )
            if (showCreateCustomer) {
                CreateCustomerView(
                    viewModel = customersViewModel,
                    // «81 2944 0042» es un teléfono aunque traiga espacios: antes caía en el NOMBRE y nacía un
                    // cliente llamado «81 2944 0042» sin teléfono (la clase de dato roto de C3).
                    initialPhone = createCustomerSearchText.takeIf { esTextoDeTelefono(it) },
                    initialName = createCustomerSearchText.takeIf { it.isNotBlank() && !esTextoDeTelefono(it) },
                    // El alta que respondió tarde para un formulario ya cerrado, o reemplazado por OTRO, no llega aquí: el cliente
                    // queda creado, pero no se liga solo a la venta (Codex, cliente en cobrar r3 #1 y r4 #2; saldo a favor r5).
                    onCustomerCreated = { customer ->
                        val fromPayLater = customerSelectionContext == CustomerSelectionContext.PAY_LATER
                        cartViewModel.setSelectedCustomer(customer)
                        showCreateCustomer = false
                        showCustomersSheet = false
                        if (fromPayLater) {
                            selectedTab = InputTab.SHORTCUTS
                            reabrirPagarDespues = true
                        }
                        customerSelectionContext = CustomerSelectionContext.GENERAL
                    },
                    onBack = { showCreateCustomer = false },
                    alta = altaDelFormulario,
                    onAlta = { altaDelFormulario = it },
                )
            } else {
                CustomersView(
                    viewModel = customersViewModel,
                    onCustomerSelected = { customer ->
                        val fromPayLater = customerSelectionContext == CustomerSelectionContext.PAY_LATER
                        // D2 (spec r4 #1): el cliente TAL COMO llegó de la lista, con su descuento; nunca se vuelve a buscar en la
                        // memoria de clientes, que deja de guardar a los 500.
                        cartViewModel.setSelectedCustomer(customer)
                        showCustomersSheet = false
                        showCreateCustomer = false
                        if (fromPayLater) {
                            selectedTab = InputTab.SHORTCUTS
                            reabrirPagarDespues = true
                        }
                        customerSelectionContext = CustomerSelectionContext.GENERAL
                    },
                    onDismiss = cerrarClientes,
                    onCreateCustomer = { searchText ->
                        createCustomerSearchText = searchText
                        altaDelFormulario = null
                        showCreateCustomer = true
                    },
                    canCreateCustomer = roleManager?.canManageCustomers ?: true,
                )
            }
        }
    }

    savedCartError?.let { message ->
        val cerrar = { savedCartError = null; tituloDelAviso = null }
        AvoqadoDialog(title = tituloDelAviso ?: "Carrito guardado", description = message, onDismiss = cerrar,
            actionButton = { PrimaryButton(text = "Entendido", onClick = cerrar, fullWidth = true) }) {}
    }

    tarjetaSinConfirmar?.let { aviso ->
        AvoqadoDialog(
            title = com.avoqado.pos.payment.domain.CardChargeDecision.NADIE_CONTESTO_TITULO,
            description = aviso,
            dismissOnClickOutside = false,
            onDismiss = { tarjetaSinConfirmar = null },
            actionButton = {
                PrimaryButton(text = "Cobrar de todas formas", onClick = { tarjetaSinConfirmar = null; proceedToPayment(dudaRevisada = true, aunSinConfirmar = true) }, fullWidth = true)
            },
        ) {}
    }

    revisionDelCobroAnterior?.let { consulta ->
        // Cerrarlo es no cobrar: se queda el carrito como estaba.
        AvoqadoDialog(
            title = "Revisando el cobro anterior…",
            description = "Esta venta ya se mandó a la terminal. Vemos si la tarjeta la pagó.",
            dismissOnClickOutside = false,
            onDismiss = { consulta.cancel(); revisionDelCobroAnterior = null },
        ) {}
    }

    payLaterError?.let { message ->
        AvoqadoDialog(
            title = "No se pudo diferir el pago",
            description = message,
            onDismiss = { payLaterError = null },
            actionButton = {
                PrimaryButton(
                    text = "Entendido",
                    onClick = { payLaterError = null },
                    fullWidth = true,
                )
            },
        ) {}
    }

    // Note dialog for keypad custom amount
    // 🔴 D5 (20-oct): una venta de vales con abono no se vacía (como Toast y Clover): el abono ya está en la caja. Se dice
    // por qué y qué hacer, en vez de un botón que no hace nada.
    if (showClearCartConfirm && cartViewModel.vaciarBloqueadoPorAbono()) {
        AvoqadoDialog(
            title = "No se puede vaciar",
            description = com.avoqado.pos.payment.presentation.VALES_CON_ABONO,
            onDismiss = { showClearCartConfirm = false },
            actionButton = {
                PrimaryButton(text = "Entendido", onClick = { showClearCartConfirm = false })
            },
            content = {},
        )
    } else if (showClearCartConfirm) {
        AvoqadoDialog(
            title = "¿Vaciar carrito?",
            description = textoDeVaciarCarrito(cartState.reservationId, citaEnOtraCuenta?.takeIf { it.reservationId == cartState.reservationId } ?: cartViewModel.citaEnOtraCuentaDe(cartState), cartViewModel.faltaPorCobrarCents(),
                cobroDetenido = cartViewModel.mensajeDeParteEnEspera() != null),
            onDismiss = { showClearCartConfirm = false },
            actionButton = {
                PrimaryButton(text = "Vaciar", onClick = {
                    // 🔴 Vaciar a mano ES terminar la venta: si sólo se vacía el
                    // carrito, el cliente se queda en el encabezado y la venta
                    // siguiente se le atribuye a él. D2: también suelta la llave de emisión de vales.
                    cartViewModel.vaciar()
                    showClearCartConfirm = false
                })
            },
            content = {},
        )
    }

    if (showComboNoSplitAlert) {
        AvoqadoDialog(
            title = "Premio combo en el carrito",
            description = com.avoqado.pos.pos.data.model.COMBO_UN_SOLO_PAGO + ".",
            onDismiss = { showComboNoSplitAlert = false },
            actionButton = { PrimaryButton(text = "Entendido", onClick = { showComboNoSplitAlert = false }) },
            content = {},
        )
    }

    if (showPackNoSplitAlert) {
        AvoqadoDialog(
            title = "Membresía en el carrito",
            description = "Las membresías se cobran en un solo pago. Cobra la membresía por separado o quítala del carrito para dividir el pago.",
            onDismiss = { showPackNoSplitAlert = false },
            actionButton = {
                PrimaryButton(
                    text = "Entendido",
                    onClick = { showPackNoSplitAlert = false },
                )
            },
            content = {},
        )
    }

    if (showPackCustomerRequired) {
        AvoqadoDialog(
            title = "Asigna un cliente",
            description = "Este cobro incluye una membresía. Asigna un cliente al carrito para poder otorgarle los créditos.",
            onDismiss = { showPackCustomerRequired = false },
            actionButton = {
                PrimaryButton(
                    text = "Entendido",
                    onClick = { showPackCustomerRequired = false },
                )
            },
            content = {},
        )
    }

    if (showNoteDialog) {
        var noteInput by remember { mutableStateOf(currentNote) }
        AvoqadoDialog(
            title = "Agregar nota",
            description = "Escribe una nota para el importe personalizado",
            onDismiss = { showNoteDialog = false },
            actionButton = {
                PrimaryButton(
                    text = "Guardar",
                    onClick = {
                        currentNote = noteInput
                        showNoteDialog = false
                    },
                    fullWidth = true,
                )
            },
        ) {
            AvoqadoPillTextField(
                value = noteInput,
                onValueChange = { noteInput = it },
                placeholder = "Nota para el importe",
            )
            if (currentNote.isNotBlank()) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                Text(
                    text = "Quitar nota",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.clickable {
                        currentNote = ""
                        showNoteDialog = false
                    },
                )
            }
        }
    }

    // Codex final #3: mientras se emite el vale, nada del catálogo ni del carrito se toca. El vale lleva la foto del
    // carrito del toque y al terminar `finalizarVenta()` lo vacía: lo agregado a media emisión se perdería sin aviso.
    // Va AL FINAL para quedar encima de todo lo de esta pantalla; los diálogos son ventanas y siguen por encima.
    if (areaOperationsState.issuing) {
        BarreraDeAtajos()   // «Emitiendo vale…» bloquea los clics: también F12/F3 (Codex r2 #4)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .panelEncima(lugar = 2)
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.28f))
                .sinElegirseConTab()
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = {},
                ),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.xl))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(AvoqadoTheme.spacing.xl),
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator()
                Text(
                    text = areaOperationsState.textoDeEspera,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

private fun CartState.paymentSnapshot(): CartState = copy(
    items = items.map { item ->
        item.copy(selectedModifiers = item.selectedModifiers.toList())
    },
)

private fun handleProductTap(
    product: Product,
    cartViewModel: CartViewModel,
    onSelectForDetail: (Product) -> Unit,
    onSelectForWeight: (Product) -> Unit,
    automatico: AutomaticoDelRenglon? = cartViewModel.automaticoDe(product),
) {
    // D8 (Codex r2): todos los toques de producto del cobro pasan por aquí (cuadrícula, Buscar y su Enter de WINDOWS, la hoja de
    // tallas, un código leído, un producto recién creado). Con el cobro abierto, nada entra al carrito ya fotografiado ni abre
    // una ficha o una captura de peso encima. D9 (Codex r3 #9): un clic que se soltó después de F12 lo dice («No entró a la
    // venta») en vez de perderse callado.
    if (cartViewModel.avisarSiElCobroEstaAbierto()) return
    when {
        // Venta por peso MANDA sobre los modificadores (MVP): el tap SIEMPRE abre la captura de
        // peso, nunca el panel de modificadores, aunque el producto tenga grupos.
        product.soldByWeight -> onSelectForWeight(product)
        product.hasModifiers -> onSelectForDetail(product)
        else -> cartViewModel.addProduct(product, automatico)
    }
}

// MARK: - iPhone Cart Sheet (full screen, matching iOS fullScreenCover)

@Composable
internal fun IPhoneCartSheet(
    cartState: com.avoqado.pos.pos.presentation.cart.CartState,
    /** D8: la tarjeta del cliente se está leyendo (Codex r1 #3: el carrito a pantalla completa tapaba el aviso de atrás). */
    buscandoCliente: Boolean,
    /** hz:6855eadb:D1 (Codex r1 #1): el carrito a pantalla completa del teléfono también lleva la franja del saldo sin confirmar. */
    saldoSinConfirmar: String?,
    onItemTap: (CartItem) -> Unit,
    onCharge: () -> Unit,
    onOrderTypeChange: (String) -> Unit = {},
    conTipoSinProductos: Boolean,
    onClearCart: () -> Unit,
    onSaveCart: () -> Unit,
    onAddCustomAmount: () -> Unit,
    onTarjetaDeRegalo: (() -> Unit)?,
    onUsarPuntos: (() -> Unit)?,
    onRemoveItem: (String) -> Unit,
    deshacerVales: com.avoqado.pos.pos.presentation.cart.DeshacerVales?,
    onDeshacerVales: () -> Unit,
    /** Descuento de la cuenta completa. 🔴 SIN default, misma lección que `onSplitPayment`. */
    onDiscountTap: () -> Unit,
    staffName: String,
    onStaffTap: () -> Unit,
    sucursal: String?,
    /**
     * "Dividir cuenta" del menú de sección. 🔴 SIN default a propósito: cuando lo
     * tenía, esta hoja simplemente no lo pasaba y el renglón se veía en el menú
     * sin hacer NADA en pantallas de teléfono. Obligar a pasarlo hace que el
     * compilador cace el próximo olvido.
     */
    onSplitPayment: () -> Unit,
    onRemoveStampReward: () -> Unit,
    premioEditable: Boolean,
    accionesDelCombo: com.avoqado.pos.pos.presentation.cart.AccionesDelCombo? = null,
    avisoDescuentoDelCliente: com.avoqado.pos.pos.presentation.cart.AvisoDescuentoDelCliente?,
    onQuitarDescuentoDelCliente: () -> Unit,
    onAccionDescuentoDelCliente: (com.avoqado.pos.pos.presentation.cart.AvisoDescuentoDelCliente.Accion) -> Unit,
    /** hz:0e9fdf20:D1. SIN default, la lección de `onSplitPayment`: que en el teléfono no se quede sin salir. */
    anticiposDelCliente: @Composable () -> Unit,
    customerName: String? = null,
    customerId: String? = null,
    onCustomerTap: () -> Unit = {},
    onCustomerRemove: () -> Unit,
    clienteQuitable: Boolean,
    sellosDelCliente: String? = null,
    premioPorVer: com.avoqado.pos.pos.presentation.cart.PremioPorVer?,
    referralCode: String = "",
    referralUiState: com.avoqado.pos.referrals.presentation.ReferralCaptureUiState =
        com.avoqado.pos.referrals.presentation.ReferralCaptureUiState.Idle,
    customerSelectedForReferral: Boolean = customerName != null,
    onReferralCodeChange: (String) -> Unit = {},
    onValidateReferral: () -> Unit = {},
    onClearReferral: () -> Unit = {},
    referralPlanAllowed: Boolean = true,
    referralPlanLabel: String = "Pro",
    referralPlanTier: PlanTier? = null,
    onDismiss: () -> Unit,
    primaryActionLabel: String? = null,
    primaryActionEnabled: Boolean = true,
) {
    BackHandler(onBack = onDismiss)   // como «Cerrar»: sin esto «Atrás» mandaba el POS al fondo (hz:94a235df:D2)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .panelEncima()
            .background(MaterialTheme.colorScheme.surface)
            .sinElegirseConTab()
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = {},
            ),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Header: "Cerrar" | "Carrito" | invisible spacer (matching iOS)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AvoqadoTheme.spacing.xl, vertical = AvoqadoTheme.spacing.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) {
                    Text(
                        text = "Cerrar",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = "Carrito",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.weight(1f))
                // Invisible spacer to balance "Cerrar" button
                Text(
                    text = "Cerrar",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.Transparent,
                )
            }

            HorizontalDivider()
            saldoSinConfirmar?.let { AvisoSaldoSinConfirmar(it) }
            if (buscandoCliente) AvisoBuscandoCliente()

            // Reuse CartPanelView
            CartPanelView(
                cartState = cartState,
                onItemTap = onItemTap,
                onCharge = onCharge,
                onOrderTypeChange = onOrderTypeChange,
                conTipoSinProductos = conTipoSinProductos,
                onClearCart = onClearCart,
                onSaveCart = onSaveCart,
                onAddCustomAmount = onAddCustomAmount,
                onTarjetaDeRegalo = onTarjetaDeRegalo,
                onUsarPuntos = onUsarPuntos,
                onRemoveItem = onRemoveItem,
                deshacerVales = deshacerVales,
                onDeshacerVales = onDeshacerVales,
                onDiscountTap = onDiscountTap,
                customerName = customerName,
                customerId = customerId,
                onCustomerTap = onCustomerTap,
                onCustomerRemove = onCustomerRemove,
                clienteQuitable = clienteQuitable,
                sellosDelCliente = sellosDelCliente,
                premioPorVer = premioPorVer,
                staffName = staffName,
                onStaffTap = onStaffTap,
                sucursal = sucursal,
                onSplitPayment = onSplitPayment,
                onRemoveStampReward = onRemoveStampReward,
                premioEditable = premioEditable,
                accionesDelCombo = accionesDelCombo,
                avisoDescuentoDelCliente = avisoDescuentoDelCliente,
                onQuitarDescuentoDelCliente = onQuitarDescuentoDelCliente,
                onAccionDescuentoDelCliente = onAccionDescuentoDelCliente,
                anticiposDelCliente = anticiposDelCliente,
                referralCode = referralCode,
                referralUiState = referralUiState,
                customerSelectedForReferral = customerSelectedForReferral,
                onReferralCodeChange = onReferralCodeChange,
                onValidateReferral = onValidateReferral,
                onClearReferral = onClearReferral,
                referralPlanAllowed = referralPlanAllowed,
                referralPlanLabel = referralPlanLabel,
                referralPlanTier = referralPlanTier,
                primaryActionLabel = primaryActionLabel,
                primaryActionEnabled = primaryActionEnabled,
            )
        }
    }
}

// MARK: - Cart Item Detail Panel (matching iOS: side panel on tablet, sheet on phone)

@Composable
internal fun CartItemDetailPanel(
    item: CartItem,
    isTablet: Boolean,
    /** hz:0dc01bdd:D3: cómo se entrega la venta; null = el giro no vende comida: ni «Para llevar» en el producto ni notas rápidas. */
    tipoDeLaVenta: String?,
    onUpdateQuantity: (Int) -> Unit,
    onUpdateNote: (String?) -> Unit,
    onToggleCortesia: (Boolean, String?) -> Unit,
    onUpdatePriceAdjustment: (Int?) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
    /** hz:3d4be3d8:D3: quitar el descuento que se puso solo (true) o volverlo a poner; null = el precio ya no se puede mover: sin botón. */
    onCambiarAutomatico: ((quitar: Boolean) -> Unit)? = null,
) {
    // Ni el panel de tablet ni el de teléfono son una hoja: sin esto «Atrás» mandaba el POS al fondo (hz:94a235df:D2).
    BackHandler(onBack = onDismiss)
    if (isTablet) {
        // Side panel overlay from right (matching iOS)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .panelEncima()
                .background(Color.Black.copy(alpha = 0.3f))
                .sinElegirseConTab()
                .clickable(onClick = onDismiss),
        ) {
            Box(
                modifier = Modifier
                    .align(com.avoqado.pos.pos.presentation.ladoDelPanel())
                    .width(400.dp)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.surface)
                    // D10 (Flautas, WINDOWS): HABILITADO a propósito, como el de la báscula. Uno deshabilitado deja pasar al
                    // fondo el Espacio/Enter que el campo no consume (y el clic en un hueco), y el fondo cierra el panel.
                    .sinElegirseConTab()
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClick = {},
                    ),
            ) {
                CartItemDetailContent(
                    item = item,
                    tipoDeLaVenta = tipoDeLaVenta,
                    onUpdateQuantity = onUpdateQuantity,
                    onUpdateNote = onUpdateNote,
                    onToggleCortesia = onToggleCortesia,
                    onUpdatePriceAdjustment = onUpdatePriceAdjustment,
                    onDelete = onDelete,
                    onDismiss = onDismiss,
                    onCambiarAutomatico = onCambiarAutomatico,
                )
            }
        }
    } else {
        // Phone: full-screen overlay (matching iOS sheet)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .panelEncima()
                .background(MaterialTheme.colorScheme.surface)
                .sinElegirseConTab()
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = {},
                ),
        ) {
            CartItemDetailContent(
                item = item,
                tipoDeLaVenta = tipoDeLaVenta,
                onUpdateQuantity = onUpdateQuantity,
                onUpdateNote = onUpdateNote,
                onToggleCortesia = onToggleCortesia,
                onUpdatePriceAdjustment = onUpdatePriceAdjustment,
                onDelete = onDelete,
                onDismiss = onDismiss,
                onCambiarAutomatico = onCambiarAutomatico,
            )
        }
    }
}

@Composable
private fun CartItemDetailContent(
    item: CartItem,
    tipoDeLaVenta: String?,
    onUpdateQuantity: (Int) -> Unit,
    onUpdateNote: (String?) -> Unit,
    onToggleCortesia: (Boolean, String?) -> Unit,
    onUpdatePriceAdjustment: (Int?) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
    onCambiarAutomatico: ((quitar: Boolean) -> Unit)?,
) {
    // Se reinicia al cambiar de articulo: sin la llave, tocar otra linea del
    // carrito con la nota abierta editaria la nota del articulo equivocado.
    var showNote by remember(item.id) { mutableStateOf(false) }
    // «Atrás» en la nota regresa al detalle, como su flecha. Va antes de la nota: la nota registra el suyo después y gana.
    BackHandler(enabled = showNote) { showNote = false }

    if (showNote) {
        NoteSubView(
            currentNote = item.itemNote ?: "",
            onSave = { nueva ->
                onUpdateNote(nueva.ifBlank { null })
                showNote = false
            },
            onClear = {
                onUpdateNote(null)
                showNote = false
            },
            onBack = { showNote = false },
            conNotasRapidas = tipoDeLaVenta != null, // null = el giro no vende comida (hz:0dc01bdd:D5)
        )
        return
    }
    // D20 (WINDOWS): Esc cierra el detalle, como su X. Con la nota abierta, Esc es de la nota (NoteSubView).
    HojaConAtajo(Key.Escape, activo = true, accion = onDismiss)

    Column(modifier = Modifier.fillMaxSize()) {
        // Con la letra grande, un nombre largo o muchos extras no cabe todo: se desplaza, y sólo «Quitar producto» se queda (hz:2eb4740a:D14).
        Column(modifier = Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        // Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AvoqadoTheme.spacing.xl),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = formatMoney(item.precioSobreSuRebaja / 100.0),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = if (item.isCortesia) Color(0xFF34C759)
                    else MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.titleLarge,
                )
                // Venta por peso: subtítulo "0.435 kg × $420.00/kg" en vez del resumen de modificadores.
                item.weightSummary?.let { summary ->
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                item.modifiersSummaryEnCaja?.let { summary ->
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Close button
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(50))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = "Cerrar",
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        HorizontalDivider()

        AutomaticoEnElDetalle(item, onCambiarAutomatico)

        // Quantity selector — oculto en líneas por peso (D9: cada pesada es 1 línea con cantidad 1)
        // y en líneas de promoción (la cantidad es parte del combo: un 2x1 ES
        // una línea de 2, y `quantity ≠ 1` junto a `promotionRef` lo rechaza el
        // server; 3 combos son 3 instancias).
        if (item.weightKg == null && !item.isPromotionLine) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AvoqadoTheme.spacing.xl, vertical = AvoqadoTheme.spacing.lg),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Cantidad",
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(modifier = Modifier.weight(1f))
            Row(
                modifier = Modifier
                    .background(
                        MaterialTheme.colorScheme.surfaceVariant,
                        RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                    )
                    .padding(horizontal = AvoqadoTheme.spacing.xxs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clickable(enabled = item.quantity > 1) {
                            onUpdateQuantity(item.quantity - 1)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Remove,
                        contentDescription = "Menos",
                        modifier = Modifier.size(18.dp),
                        tint = if (item.quantity > 1) MaterialTheme.colorScheme.onSurface
                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                    )
                }
                CantidadTecleable(cantidad = item.quantity, onCantidad = onUpdateQuantity)
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clickable { onUpdateQuantity(item.quantity + 1) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Add,
                        contentDescription = "Mas",
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        HorizontalDivider()
        } // fin del bloque de cantidad (oculto para líneas por peso)

        // Note section
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { showNote = true }
                .padding(horizontal = AvoqadoTheme.spacing.xl, vertical = AvoqadoTheme.spacing.lg),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Filled.Edit,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Nota del producto",
                    style = MaterialTheme.typography.bodyMedium,
                )
                item.itemNote?.let { note ->
                    if (note.isNotEmpty()) {
                        Text(
                            text = note,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
            Icon(
                Icons.Filled.ChevronRight,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        PastillaDelProducto(item, tipoDeLaVenta, onUpdateNote, Modifier.padding(start = 56.dp, bottom = AvoqadoTheme.spacing.lg))

        HorizontalDivider(modifier = Modifier.padding(start = 56.dp))

        // Cortesia toggle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    if (item.isCortesia) {
                        onToggleCortesia(false, null)
                    } else {
                        onToggleCortesia(true, "Cortesía del administrador")
                    }
                }
                .padding(horizontal = AvoqadoTheme.spacing.xl, vertical = AvoqadoTheme.spacing.lg),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Filled.CardGiftcard,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Cortesía",
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (item.isCortesia) {
                    Text(
                        text = item.cortesiaReason ?: "Activado",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF34C759),
                    )
                }
            }
            Icon(
                Icons.Filled.ChevronRight,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        } // fin de lo que se desplaza

        // Delete button at bottom
        HorizontalDivider()
        TextButton(
            onClick = onDelete,
            modifier = Modifier
                .fillMaxWidth()
                .padding(AvoqadoTheme.spacing.xl),
        ) {
            Text(
                text = "Quitar producto",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

// MARK: - Search Bar (matching iOS: pill search + refresh + barcode buttons)

@Composable
private fun SearchBarView(
    isLoading: Boolean,
    onSearchTap: () -> Unit,
    onRefresh: () -> Unit,
    onBarcodeScan: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AvoqadoTheme.spacing.xl)
            .padding(top = AvoqadoTheme.spacing.xxl, bottom = AvoqadoTheme.spacing.xxl),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
    ) {
        // Search field (tappable pill)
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
                modifier = Modifier.weight(1f),
            )
            TeclaDeAtajo("F3")
        }

        // Refresh button
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .clickable(onClick = onRefresh),
            contentAlignment = Alignment.Center,
        ) {
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                )
            } else {
                Icon(
                    Icons.Filled.Refresh,
                    contentDescription = "Actualizar productos",
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        // Barcode scanner button
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .clickable(onClick = onBarcodeScan),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.QrCodeScanner,
                contentDescription = "Escanear código de barras",
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

// MARK: - Tab Selector (matching iOS: underline style tabs)

@Composable
private fun TabSelectorView(
    tabs: List<InputTab>,
    selectedTab: InputTab,
    onTabSelected: (InputTab) -> Unit,
) {
    val fila = rememberScrollState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .ruedaDeLado(fila)
            .horizontalScroll(fila)
            .padding(horizontal = AvoqadoTheme.spacing.xl)
            .padding(bottom = AvoqadoTheme.spacing.xxs),
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg),
    ) {
        tabs.forEach { tab ->
            val isSelected = selectedTab == tab
            Column(
                modifier = Modifier
                    .width(IntrinsicSize.Max)
                    .clickable { onTabSelected(tab) },
            ) {
                Text(
                    text = tab.label,
                    style = if (isSelected) {
                        MaterialTheme.typography.titleSmall
                    } else {
                        MaterialTheme.typography.bodyMedium
                    },
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    softWrap = false,
                )
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                        .background(
                            if (isSelected) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                Color.Transparent
                            },
                        ),
                )
            }
        }
    }
}

// MARK: - iPhone Cart Bar (black bar at bottom)

@Composable
private fun IPhoneCartBar(
    itemCount: Int,
    total: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.inverseSurface)
            .clickable(onClick = onClick)
            .padding(horizontal = AvoqadoTheme.spacing.xl, vertical = AvoqadoTheme.spacing.lg),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Cart badge
        Text(
            text = "$itemCount",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.inverseSurface,
            modifier = Modifier
                .background(
                    MaterialTheme.colorScheme.error,
                    RoundedCornerShape(50),
                )
                .padding(horizontal = 6.dp, vertical = 2.dp),
        )

        Spacer(modifier = Modifier.weight(1f))

        Text(
            text = "Ver carrito",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.inverseOnSurface,
        )

        Spacer(modifier = Modifier.weight(1f))

        Text(
            text = total,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.inverseOnSurface,
        )
    }
}

/**
 * Lo que lee la pistola o la cámara sólo entra a la venta con el cobro CERRADO. Con el cobro abierto, el carrito se vacía
 * al confirmarlo y lo escaneado se perdía sin cobrarse (pendiente del 19-oct); iOS ya lo ignora así (`CheckoutView`,
 * `guard !showPaymentFlow`). Mientras se emite un vale, tampoco: al terminar se vacía el carrito (Codex final #3).
 */
/**
 * 🔴 DINERO (regla 10, rediseño r7, 21-oct). Una venta de vales con abono que el carrito ya no trae (salió por cualquier
 * puerta: cambiar usuario, reimprimir, reiniciar…). Fijo hasta que se cobre su saldo, como Toast deja la cuenta abierta.
 * Mismo texto en iOS.
 */
@Composable
private fun AvisoSaldoDeVales(saldo: com.avoqado.pos.pos.presentation.cart.SaldoDeVales, onCobrar: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(com.avoqado.pos.designsystem.theme.Warning.copy(alpha = 0.15f))
            .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Venta de vales con saldo pendiente: ${com.avoqado.pos.core.util.formatMoneyFromCents(saldo.saldoCents)}",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
        PrimaryButton(text = "Cobrar saldo", onClick = onCobrar)
    }
}

/** hz:fb957f68:D2: el aviso de un vale que no salió en papel se cerró con la X. Fija hasta que salga o el vale ya no sirva. */
@Composable
private fun AvisoValesSinPapel(estado: AreaTicketOperationsState, onReimprimir: () -> Unit) {
    val texto = textoDeValesSinPapel(estado.enLaFranja) ?: return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(com.avoqado.pos.designsystem.theme.Warning.copy(alpha = 0.15f))
            .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = texto,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
        PrimaryButton(text = "Reimprimir", onClick = onReimprimir, enabled = !estado.submitting && !estado.preparingPdf)
    }
}

/** hz:6855eadb:D1: fija mientras un cobro con saldo de este aparato siga sin respuesta; se quita sola al confirmarse o rechazarse. */
@Composable
private fun AvisoSaldoSinConfirmar(texto: String) {
    Text(
        text = texto,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .fillMaxWidth()
            .background(com.avoqado.pos.designsystem.theme.Warning.copy(alpha = 0.15f))
            .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.sm),
    )
}

/**
 * D8 (hz:ca384958): con WiFi lento la tarjeta digital del cliente tarda 7–9 s en leerse y el carrito se veía igual: la cajera volvía a
 * escanear o cobraba sin el cliente (y se perdía el sello o el premio). Mientras se lee, la caja lo dice.
 */
@Composable
private fun AvisoBuscandoCliente() {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
        Text(
            text = "Buscando cliente…",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

internal fun codigoEntraALaVenta(cobroAbierto: Boolean, emitiendoVale: Boolean): Boolean = !cobroAbierto && !emitiendoVale

/**
 * hz:bddf63f4:D1 (Codex r3 #4): con «Clientes» o «Crear producto» encima, un disparo no le agrega un PRODUCTO a la venta de atrás: la cajera
 * no vería qué entró, como en la cuenta de la mesa. Lo demás sigue como antes, con su aviso (r4 #3 y #4): la tarjeta del cliente y su «Sin
 * conexión», el vale (ya quedó apartado al leerlo) y su «¡Vale agregado!», «Producto no encontrado». PURA.
 */
internal fun disparoEntraConPanel(panelEncima: Boolean, esProducto: Boolean): Boolean = !panelEncima || !esProducto

/**
 * hz:bddf63f4:D1: con la nota, la cortesía o el motivo de la ficha a medio escribir, este disparo los borraría: en el teléfono la ficha
 * tapa la caja y se cierra; en tableta la cambia otro producto con opciones. No entra, como en la cuenta de la mesa. PURA.
 */
internal fun borraLoEscrito(fichaAMedias: Boolean, isTablet: Boolean, abreLaFicha: Boolean): Boolean =
    fichaAMedias && (!isTablet || abreLaFicha)

/** hz:797e1cc9:D2: de quién es el premio que la cajera tocó, en qué venta estaba y qué contestó el SERVIDOR (null = leyendo). */
internal data class PremioTocado(
    val clienteId: String, val venta: String, val lectura: com.avoqado.pos.loyalty.data.LecturaDeTarjeta? = null,
) {
    /** Lo que enseña el aviso del escaneo; vacía mientras se lee o si no se pudo. El SERVIDOR no manda el nombre: lo pone la caja. */
    fun tarjeta(nombre: String?) = ((lectura as? com.avoqado.pos.loyalty.data.LecturaDeTarjeta.Leida)?.tarjeta
        ?: com.avoqado.pos.loyalty.data.WalletScanResponse(found = true))
        .copy(customer = com.avoqado.pos.loyalty.data.ScannedCustomer(clienteId, nombre))
}

/** La respuesta llena SÓLO el aviso que la pidió: uno que ya se cerró no revive con ella (Codex código r3 #1). PURA. */
internal fun PremioTocado?.conLectura(pedido: PremioTocado, leida: com.avoqado.pos.loyalty.data.LecturaDeTarjeta): PremioTocado? =
    if (this == pedido) pedido.copy(lectura = leida) else this

/**
 * La tarjeta digital leída se liga a la venta sólo si la venta y su cliente siguen siendo los de cuando se escaneó (Codex, cliente en
 * cobrar r3 #1; D8 Codex r3 #1: «Vaciar» a media lectura con las dos ventas sin cliente). PURA.
 */
internal fun tarjetaLeidaSeAplica(clienteAlEscanear: String?, ventaAlEscanear: String, clienteAhora: String?, ventaAhora: String): Boolean =
    clienteAhora == clienteAlEscanear && ventaAhora == ventaAlEscanear

/** Lo que dice el aviso de un código que no es de ningún producto: sólo invita a crearlo a quien puede (D4). PURA. */
internal fun textoDeCodigoDesconocido(codigo: String, puedeCrear: Boolean): String =
    if (puedeCrear) {
        "No existe un producto con el código $codigo. ¿Quieres crear uno nuevo?"
    } else {
        "No existe un producto con el código $codigo. Pídele a quien administra el negocio que lo dé de alta."
    }

/** El botón del aviso de código desconocido: «Crear nuevo» sólo a quien puede dar de alta; a los demás, cerrar (D4). PURA. */
internal fun botonDeCodigoDesconocido(puedeCrear: Boolean): String = if (puedeCrear) "Crear nuevo" else "Entendido"

/**
 * «Cobrar con esta tarjeta» (D9 Codex r3 #3; rumbo A, Codex rumbo A r1 #4): la tarjeta elegida sólo se queda si el cobro de ESTA venta se
 * abrió o espera su motivo (la ventana sigue con este cobro, r4 #2). Si una puerta lo frenó (el PIN del gerente, un aviso, la cotización
 * del combo), se suelta: el siguiente «Cobrar» puede ser de otra venta y abriría «Pagar con saldo» con la tarjeta de otra clienta. PURA.
 */
internal fun seQuedaLaTarjetaElegida(cobroAbierto: Boolean, esperaElMotivo: Boolean): Boolean = cobroAbierto || esperaElMotivo

/**
 * hz:62375354:D5: el texto de «¿Vaciar carrito?». Si el cobro ya supo que esta cita se cobra en otra cuenta, no dice que queda SIN cobro
 * (empujaría a la CAJERA a cobrarla otra vez): repite dónde va y que vaciar no pierde nada.
 */
internal fun textoDeVaciarCarrito(
    reservationId: String?,
    cita: com.avoqado.pos.payment.presentation.PaymentFlowViewModel.CitaEnOtraCuenta?,
    /** hz:427d8cf9:D4: lo que le falta a una venta con una parte ya cobrada; null = no es una. */
    faltaPorCobrarCents: Int? = null,
    cobroDetenido: Boolean = false,
): String = when {
    faltaPorCobrarCents != null -> listOfNotNull(
        com.avoqado.pos.pos.presentation.cart.vaciarVentaAMedias(faltaPorCobrarCents, cobroDetenido),
        reservationId?.let { textoDeVaciarCarrito(it, cita) },
    ).joinToString("\n\n")
    reservationId == null -> "Se quitarán todos los productos del carrito."
    cita != null && cita.reservationId == reservationId -> "${cita.motivo}\n\nAl vaciar el carrito, la inscripción se mantiene y no se pierde nada."
    else -> "Este carrito tiene una clase con inscripción activa. Al vaciarlo, la inscripción se mantiene SIN cobro — cóbrala después o cancélala desde el calendario."
}
