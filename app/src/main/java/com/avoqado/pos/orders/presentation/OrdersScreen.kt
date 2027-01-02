package com.avoqado.pos.orders.presentation

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.runtime.saveable.rememberSaveable
import com.avoqado.pos.core.util.Plurales
import com.avoqado.pos.core.util.aCentavos
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.designsystem.components.CircleBackButton
import com.avoqado.pos.designsystem.components.AvoqadoBrandLoader
import androidx.compose.material.icons.filled.AttachMoney
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Payments
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.SwapHoriz
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.SecondaryButton
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.avoqado.pos.designsystem.components.ruedaDeLado
import com.avoqado.pos.onlineorders.data.VentanaALaVista
import com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea
import com.avoqado.pos.transactions.presentation.RETIRADO_POR_LA_APP
import com.avoqado.pos.transactions.presentation.SubirAlInicioDeLaLista
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import com.avoqado.pos.designsystem.components.AvoqadoRefreshable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Error
import com.avoqado.pos.designsystem.theme.Info
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.designsystem.theme.Warning
import com.avoqado.pos.orders.data.model.OrderDetail
import com.avoqado.pos.orders.data.model.OrderDetailItem
import com.avoqado.pos.orders.data.model.OrderPaymentInfo
import com.avoqado.pos.orders.data.model.OrderStatus
import com.avoqado.pos.orders.data.model.OrderSummary
import com.avoqado.pos.orders.data.model.PaymentStatus
import com.avoqado.pos.orders.data.model.horaDeSuCita
import com.avoqado.pos.payment.presentation.automaticoDe
import androidx.compose.runtime.remember
import java.util.Locale

// MARK: - File-level constants

// internal (no private): Task 7b necesita leer/probar esto desde MoreMenuScreen.kt
// y desde el test de OrdersViewModel — visibilidad de módulo, no de paquete.
internal data class FilterOption(val label: String, val value: String?)

/**
 * Lo que el servidor interpreta como "abierta" (`end-of-day.mobile.service.ts:60-63`):
 * Order.status NOT IN (COMPLETED, CANCELLED, DELETED). El endpoint de lista
 * (`order.mobile.service.ts:354-357`) ya acepta esta cadena tal cual — no hay
 * cambio de servidor.
 */
internal const val OPEN_ORDERS_STATUS_FILTER = "PENDING,CONFIRMED,PREPARING,READY"

internal val statusFilters = listOf(
    FilterOption("Todos", null),
    FilterOption("Abiertas", OPEN_ORDERS_STATUS_FILTER),
    FilterOption("Pendientes", "PENDING"),
    FilterOption("Completados", "COMPLETED"),
    FilterOption("Cancelados", "CANCELLED"),
)

// Status badge color constants (avoids Color.copy() allocations on every recomposition)
private val OrderPendingBg = Warning.copy(alpha = 0.15f)
private val OrderCompletedBg = Success.copy(alpha = 0.15f)
private val OrderConfirmedBg = Info.copy(alpha = 0.15f)
private val OrderCancelledBg = Error.copy(alpha = 0.15f)
private val PaymentPendingBg = Warning.copy(alpha = 0.15f)
private val PaymentPartialBg = Info.copy(alpha = 0.15f)
private val PaymentPaidBg = Success.copy(alpha = 0.15f)
private val WarningSubtleBg = Warning.copy(alpha = 0.1f)

private val detailDateOutputFormatter = java.time.format.DateTimeFormatter
    .ofPattern("dd/MM/yyyy HH:mm", Locale("es", "MX"))

// MARK: - Main Entry Point

@Composable
fun OrdersScreen(
    isTablet: Boolean,
    onDismiss: () -> Unit,
    viewModel: OrdersViewModel = hiltViewModel(),
    // Task 7b: "Cierre del día → Cuentas abiertas" abre esta pantalla YA
    // filtrada. null (el botón "Pedidos" normal) SIEMPRE termina en "Todos"
    // — Ronda de arreglo 1 (2026-09-04): si el ViewModel ya traía otro
    // filtro puesto de una visita anterior, se resetea (ver
    // applyInitialStatusFilter más abajo).
    initialStatusFilter: String? = null,
) {
    // Overlay del Más (spec de refresco §4.8): LaunchedEffect cubre el "al
    // mostrarse" (el ON_RESUME de la Activity NO dispara al abrir un overlay)
    // y LifecycleResumeEffect el regreso desde background. La duplicación la
    // absorbe el single-flight del gate.
    //
    // Unit YA garantiza "una vez por ENTRADA a la pantalla", sin cambiar la
    // llave: en MoreMenuScreen.kt, `if (showOrders) { OrdersScreen(...) }` es
    // condicional ESTRUCTURAL de Compose — al cerrar (showOrders = false)
    // este composable se DESMONTA por completo (el subárbol se descarta y
    // este LaunchedEffect se cancela); al reabrir es una instancia de
    // composición NUEVA, así que el efecto vuelve a correr desde cero. Lo
    // que SÍ sobrevive a ese ciclo de desmontar/remontar es el propio
    // OrdersViewModel: hiltViewModel() sin key lo resuelve del ViewModelStore
    // del NavBackStackEntry de "Más" (el ViewModelStoreOwner ambiental), no
    // del propio OrdersScreen. Por eso el estado que hay que resetear vive
    // en applyInitialStatusFilter (que lee el filtro ACTUAL del ViewModel),
    // no en esta llave.
    LaunchedEffect(Unit) { applyInitialStatusFilter(viewModel, initialStatusFilter) }
    LifecycleResumeEffect(Unit) {
        viewModel.autoRefresh()
        onPauseOrDispose { }
    }
    // D22: mientras «Pedidos» se ve, el pedido que no abrió sin red se vuelve a pedir solo al volver la conexión.
    val duenoDelCicloDeVida = LocalLifecycleOwner.current
    LaunchedEffect(viewModel, duenoDelCicloDeVida) {
        duenoDelCicloDeVida.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // En WINDOWS el ciclo de vida sigue RESUMED con la ventana minimizada (Codex r4 #5).
            VentanaALaVista.aLaVista.collectLatest { seVe ->
                // D12 (Codex r3 H4): y al irse la red, el pedido a la vista se respalda con la copia sin otra consulta.
                if (seVe) kotlinx.coroutines.coroutineScope {
                    launch { viewModel.copiaAlPerderLaRed() }
                    launch { viewModel.recargarSolaMientrasSeVe() }
                    viewModel.reabrirAlVolverLaRed()
                }
            }
        }
    }

    var cuentaCancelada by rememberSaveable { mutableStateOf(false) }
    if (isTablet) {
        TabletOrdersLayout(viewModel = viewModel, onDismiss = onDismiss, onCuentaCancelada = { cuentaCancelada = true })
    } else {
        PhoneOrdersLayout(viewModel = viewModel, onDismiss = onDismiss, onCuentaCancelada = { cuentaCancelada = true })
    }
    if (cuentaCancelada) com.avoqado.pos.designsystem.components.AvoqadoSuccessToast(
        message = "Cuenta cancelada", onDismiss = { cuentaCancelada = false })
}

/**
 * Qué hacer al abrir la pantalla con un filtro inicial opcional (Task 7b).
 * Con valor: aplica ESE filtro (arranca con su pill seleccionado y la lista
 * ya filtrada) — `setStatusFilter` ya invalida y refresca.
 *
 * Con null: SIEMPRE termina en "Todos" (Ronda de arreglo 1, 2026-09-04).
 * `OrdersViewModel` es un `@HiltViewModel` COMPARTIDO por toda la visita a
 * "Más" — sobrevive a cerrar y reabrir esta pantalla (ver el comentario de
 * `OrdersScreen` arriba) —, así que si el filtro que trae puesto NO es null
 * (alguien entró antes por "Cuentas abiertas"), hay que RESETEARLO con
 * `setStatusFilter(null)`, que invalida y vuelve a pedir sin `status`. Sólo
 * cuando el filtro YA es null se usa el `autoRefresh()` de siempre — evita
 * invalidar el TTL de refresco en el camino más común (abrir "Pedidos"
 * cuando nadie tocó ningún filtro todavía).
 *
 * Pura y sin Compose a propósito, para poder probarla directo contra el
 * ViewModel (ver `OrdersViewModelInitialFilterTest`) sin infraestructura de
 * UI — así se prueba con el mismo mock que ya usan los tests existentes de
 * `setStatusFilter`.
 */
internal fun applyInitialStatusFilter(viewModel: OrdersViewModel, initialStatusFilter: String?) {
    when {
        initialStatusFilter != null -> viewModel.setStatusFilter(initialStatusFilter)
        viewModel.statusFilter.value != null -> viewModel.setStatusFilter(null)
        else -> viewModel.autoRefresh()
    }
}

// MARK: - Tablet Layout (40/60 split)

@Composable
private fun TabletOrdersLayout(
    viewModel: OrdersViewModel,
    onDismiss: () -> Unit,
    onCuentaCancelada: () -> Unit,
) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val listWidth = maxWidth * 0.4f

        Row(modifier = Modifier.fillMaxSize()) {
            // Left panel: order list (40%)
            OrderListView(
                viewModel = viewModel,
                isTablet = true,
                onBack = onDismiss,
                modifier = Modifier
                    .width(listWidth)
                    .fillMaxHeight(),
            )

            // Hairline divider
            Box(
                modifier = Modifier
                    .width(0.5.dp)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.outlineVariant),
            )

            // Right panel: detail (60%)
            OrderDetailPanel(
                viewModel = viewModel,
                onCuentaCancelada = onCuentaCancelada,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            )
        }
    }
}

internal enum class HostDelDetalle { TELEFONO, TABLETA }

internal sealed interface EstadoDelDetalle {
    data object Lista : EstadoDelDetalle
    data object Vacio : EstadoDelDetalle
    data object Cargando : EstadoDelDetalle
    data class Detalle(val pedido: OrderDetail) : EstadoDelDetalle
    data class Fallo(val mensaje: String) : EstadoDelDetalle
}

internal fun estadoDelDetalle(
    host: HostDelDetalle,
    selectedOrderId: String?,
    isLoadingDetail: Boolean,
    selectedOrder: OrderDetail?,
    errorMessage: String?,
    /** T12b: hay un cobro abierto encima (`PaymentOverlayState.isPaying`) y el último detalle visto ([ultimoDetalleVisto]). */
    cobrando: Boolean = false,
    ultimo: OrderDetail? = null,
): EstadoDelDetalle = when {
    selectedOrderId == null -> if (host == HostDelDetalle.TELEFONO) EstadoDelDetalle.Lista else EstadoDelDetalle.Vacio
    // T12b (punto 4): con un cobro abierto, una recarga que vuelve a cargar o falla (5xx, 404) no desmonta el detalle ni el cobro:
    // se queda el último de ESA cuenta (el aviso dice la razón). Al cerrar el cobro se pinta lo que diga la cuenta.
    cobrando && ultimo != null && ultimo.id == selectedOrderId && (isLoadingDetail || selectedOrder?.id != selectedOrderId) ->
        EstadoDelDetalle.Detalle(ultimo)
    isLoadingDetail -> EstadoDelDetalle.Cargando
    selectedOrder?.id == selectedOrderId -> EstadoDelDetalle.Detalle(selectedOrder)
    else -> EstadoDelDetalle.Fallo(errorMessage ?: "No se pudo cargar la cuenta")
}

/**
 * Final fix (F3, Codex #4 = I-1): la copia que respalda el detalle sólo COBRA mientras ese pedido está sin red (`OrdersRepository.detalleSinRed`,
 * que sólo deja una lectura que nadie contestó o una pérdida de red de verdad). Con el servidor contestando (aunque sea mal) sólo se ve.
 */
internal fun copiaParaCobrar(copia: com.avoqado.pos.orders.data.CuentaGuardada?, detalleSinRed: String?): com.avoqado.pos.orders.data.CuentaGuardada? =
    copia?.takeIf { it.cuenta.id == detalleSinRed }

/** O1: la cuenta de tarjetas PAGADA va a su pantalla de resultado, pero no a media cobranza (desmontaría el cobro y su cambio). */
internal fun vaACuentaDeTarjetas(pedido: OrderDetail, cobrando: Boolean): Boolean =
    pedido.esCuentaDeTarjetas && pedido.orderPaymentStatus == PaymentStatus.PAID && !cobrando

/** T12b: el último detalle visto. Una recarga que falla lo deja en null en el repositorio, y un cobro abierto lo sigue necesitando. */
@Composable
private fun ultimoDetalleVisto(selectedOrder: OrderDetail?): OrderDetail? {
    val ultimo = remember { mutableStateOf(selectedOrder) }
    SideEffect { if (selectedOrder != null) ultimo.value = selectedOrder }
    return selectedOrder ?: ultimo.value
}

@Composable
private fun FalloDelDetalle(mensaje: String, onReintentar: () -> Unit, onBack: (() -> Unit)? = null) {
    Column(Modifier.fillMaxSize().padding(AvoqadoTheme.spacing.lg)) {
        if (onBack != null) CircleBackButton(onClick = onBack)
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg)) {
                Text(mensaje, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
                PrimaryButton(text = "Reintentar", onClick = onReintentar)
            }
        }
    }
}

// MARK: - Phone Layout

@Composable
private fun PhoneOrdersLayout(
    viewModel: OrdersViewModel,
    onDismiss: () -> Unit,
    onCuentaCancelada: () -> Unit,
) {
    DetalleDeUnaCuenta(viewModel, onBack = { viewModel.clearSelection() }, onCuentaCancelada = onCuentaCancelada) {
        OrderListView(
            viewModel = viewModel,
            isTablet = false,
            onBack = onDismiss,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/**
 * El detalle de la cuenta elegida a pantalla completa (el del teléfono): cargando, falló o la cuenta con sus acciones. Sin cuenta elegida
 * pinta [sinCuenta]. D39 v3: el atajo «Usar puntos» lo abre encima de Cobrar con su propio [OrdersViewModel].
 */
@Composable
internal fun DetalleDeUnaCuenta(
    viewModel: OrdersViewModel,
    onBack: () -> Unit,
    onCuentaCancelada: () -> Unit,
    sinCuenta: @Composable () -> Unit,
) {
    val selectedOrder by viewModel.selectedOrder.collectAsState()
    val selectedOrderId by viewModel.selectedOrderId.collectAsState()
    val isLoadingDetail by viewModel.isLoadingDetail.collectAsState()
    val errorMessage by viewModel.errorMessage.collectAsState()
    val detalleDeLaCopia by viewModel.detalleDeLaCopia.collectAsState()
    val detalleSinRed by viewModel.detalleSinRed.collectAsState()
    val cobrando by com.avoqado.pos.payment.domain.PaymentOverlayState.isPaying.collectAsState()
    val ultimo = ultimoDetalleVisto(selectedOrder)
    val isReimprimiendoComanda by viewModel.isReimprimiendoComanda.collectAsState()
    val mensajeDeReimpresion by viewModel.mensajeDeReimpresion.collectAsState()
    val ofreceComanda by viewModel.ofreceComanda.collectAsState()

    // Como la flecha del detalle: de vuelta a la lista (hz:94a235df:D12). A media cobranza no: se desmontaría el cobro.
    BackHandler(enabled = selectedOrderId != null && !cobrando) {
        val eraDeTarjetas = selectedOrder?.let { vaACuentaDeTarjetas(it, false) } == true
        onBack()
        if (eraDeTarjetas) viewModel.invalidateAndRefresh()
    }

    when (val estado = estadoDelDetalle(HostDelDetalle.TELEFONO, selectedOrderId, isLoadingDetail, selectedOrder, errorMessage, cobrando, ultimo)) {
        is EstadoDelDetalle.Detalle -> {
            val pedido = estado.pedido
            // Show detail full screen on phone
            if (vaACuentaDeTarjetas(pedido, cobrando)) {
                com.avoqado.pos.giftcards.presentation.CuentaDeTarjetasScreen(pedido.id,onSalir={
                    viewModel.clearSelection();viewModel.invalidateAndRefresh()
                })
            } else OrderDetailView(
                order = pedido,
                onCuentaActualizada = { viewModel.invalidateAndRefresh(); viewModel.selectOrder(pedido.id) },
                onSalioSinCobrar = { viewModel.invalidateAndRefresh(); viewModel.refrescarDetalle(pedido.id) },
                onCuentaCancelada = onCuentaCancelada,
                onBack = onBack,
                modifier = Modifier.fillMaxSize(),
                isReimprimiendoComanda = isReimprimiendoComanda,
                mensajeDeReimpresion = mensajeDeReimpresion,
                onReimprimirComanda = { viewModel.reimprimirComanda(pedido.id) }.takeIf { ofreceComanda },
                ticket = ticketDelPedido(viewModel, pedido),
                avisoSinRed = errorMessage.takeIf { detalleDeLaCopia != null || pedido !== selectedOrder },
                copia = copiaParaCobrar(detalleDeLaCopia, detalleSinRed),
                onReintentarDetalle = { viewModel.refrescarDetalle(pedido.id) },
            )
        }
        EstadoDelDetalle.Cargando -> {
            // Loading detail
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                AvoqadoBrandLoader(size = 72.dp)
            }
        }
        is EstadoDelDetalle.Fallo -> FalloDelDetalle(estado.mensaje,
            onReintentar = { selectedOrderId?.let(viewModel::selectOrder) },
            onBack = onBack)
        else -> sinCuenta()
    }
}

// MARK: - Order List View

@Composable
internal fun OrderListView(
    viewModel: OrdersViewModel,
    isTablet: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val lista by viewModel.lista.collectAsState() // D6: filas y aviso con la regla de lo elegido
    val orders = lista.filas
    val isLoading by viewModel.isLoading.collectAsState()
    val isLoadingMore by viewModel.isLoadingMore.collectAsState()
    val falloAlCargarMas by viewModel.falloAlCargarMas.collectAsState()
    val hasMore by viewModel.hasMore.collectAsState()
    val searchText by viewModel.searchText.collectAsState()
    val statusFilter by viewModel.statusFilter.collectAsState()
    val selectedOrderId by viewModel.selectedOrderId.collectAsState()
    val avisoDeLaLista = lista.aviso
    // Frescura: a qué hora se leyó del SERVIDOR lo que se ve (null = la copia); «Cobrada en <caja>» gana si el registro es más nuevo.
    val lecturaDelServidorEn by viewModel.lecturaDelServidorEn.collectAsState()

    val grouped = remember(orders) { viewModel.groupOrdersByDate(orders) }

    Column(
        modifier = modifier.background(MaterialTheme.colorScheme.surface),
    ) {
        // Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = AvoqadoTheme.spacing.lg,
                    end = AvoqadoTheme.spacing.lg,
                    top = AvoqadoTheme.spacing.xl,
                    bottom = AvoqadoTheme.spacing.sm,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircleBackButton(onClick = onBack)
            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
            Text(
                text = "Cuentas",
                style = MaterialTheme.typography.headlineLarge,
                modifier = Modifier.weight(1f),
            )
        }

        // Search bar
        OrderSearchBar(
            value = searchText,
            onValueChange = { viewModel.updateSearch(it) },
            modifier = Modifier.padding(
                horizontal = AvoqadoTheme.spacing.lg,
                vertical = AvoqadoTheme.spacing.sm,
            ),
        )

        // Status filter pills
        StatusFilterRow(
            currentFilter = statusFilter,
            onFilterSelected = { viewModel.setStatusFilter(it, porLaPersona = true) },
        )

        // D12: sin red, la lista dice de qué hora es lo que enseña (estado normal, nunca en rojo). T12b: o que buscar necesita
        // internet, o que el servidor contestó mal (no es «Sin conexión»).
        avisoDeLaLista?.let { texto ->
            com.avoqado.pos.customers.presentation.AvisoSinRedDeClientes(
                texto = texto,
                modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.xs),
            )
        }

        // Content — envuelto con el gesto de refresco (spec §4.7):
        // isRefreshing = SOLO el gesto manual, nunca la carga inicial.
        val isManualRefreshing by viewModel.isManualRefreshing.collectAsState()
        AvoqadoRefreshable(
            isRefreshing = isManualRefreshing,
            onRefresh = viewModel::manualRefresh,
            modifier = Modifier.fillMaxSize(),
        ) {
        when {
            isLoading && orders.isEmpty() -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    AvoqadoBrandLoader(size = 72.dp)
                }
            }
            // T12b: vacía por una búsqueda sin red, el aviso de arriba lo dice; «No se encontraron pedidos» mentiría.
            orders.isEmpty() -> if (avisoDeLaLista == null) OrdersEmptyState()
            else -> {
                // hz:6745134d:D1: la primera cuenta del día entra arriba de lo que se veía; como en Ventas, si la lista estaba hasta
                // arriba sube para enseñarla, y si la cajera ya había bajado no se mueve.
                val listState = rememberLazyListState()
                SubirAlInicioDeLaLista(listState, primeraLlave = grouped.firstOrNull()?.let { (dateGroup, _) -> "header_$dateGroup" })
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(horizontal = AvoqadoTheme.spacing.lg),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    grouped.forEach { (dateGroup, groupOrders) ->
                        item(key = "header_$dateGroup") {
                            Text(
                                text = dateGroup.uppercase(Locale.getDefault()),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(
                                    top = AvoqadoTheme.spacing.xl,
                                    bottom = AvoqadoTheme.spacing.sm,
                                ),
                            )
                        }

                        itemsIndexed(groupOrders, key = { _, order -> order.id }) { index, order ->
                            val isSelected = isTablet && selectedOrderId == order.id

                            OrderRow(
                                order = order,
                                cosa = viewModel.cosa,
                                isSelected = isSelected,
                                lecturaDelServidorEn = lecturaDelServidorEn,
                                onClick = { viewModel.selectOrder(order.id) },
                            )

                            // Trigger load-more when last item is visible. También cuando llega otra lista que acaba en el mismo renglón
                            // (otro filtro, una recarga): lo pedido para la anterior ya no cuenta (hz:6745134d:D3).
                            if (index == groupOrders.lastIndex && dateGroup == grouped.lastOrNull()?.first) {
                                LaunchedEffect(order.id, lecturaDelServidorEn) {
                                    viewModel.loadMore()
                                }
                            }
                        }
                    }

                    if (falloAlCargarMas && hasMore) { // sin red ya no hay más que pedir: un botón que no hace nada, no
                        item(key = "fallo_al_cargar_mas") {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = AvoqadoTheme.spacing.sm),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "No se pudieron cargar más cuentas",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = viewModel::loadMore) { Text("Reintentar") }
                            }
                        }
                    }

                    // Loading more indicator
                    if (isLoadingMore) {
                        item {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(AvoqadoTheme.spacing.lg),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                            }
                        }
                    }
                }
            }
        }
        }
    }
}

// MARK: - Order Detail Panel (tablet right side)

@Composable
private fun OrderDetailPanel(
    viewModel: OrdersViewModel,
    onCuentaCancelada: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val selectedOrder by viewModel.selectedOrder.collectAsState()
    val selectedOrderId by viewModel.selectedOrderId.collectAsState()
    val isLoadingDetail by viewModel.isLoadingDetail.collectAsState()
    val errorMessage by viewModel.errorMessage.collectAsState()
    val detalleDeLaCopia by viewModel.detalleDeLaCopia.collectAsState()
    val detalleSinRed by viewModel.detalleSinRed.collectAsState()
    val cobrando by com.avoqado.pos.payment.domain.PaymentOverlayState.isPaying.collectAsState()
    val ultimo = ultimoDetalleVisto(selectedOrder)
    val isReimprimiendoComanda by viewModel.isReimprimiendoComanda.collectAsState()
    val mensajeDeReimpresion by viewModel.mensajeDeReimpresion.collectAsState()
    val ofreceComanda by viewModel.ofreceComanda.collectAsState()

    Box(
        modifier = modifier.background(MaterialTheme.colorScheme.surface),
    ) {
        when (val estado = estadoDelDetalle(HostDelDetalle.TABLETA, selectedOrderId, isLoadingDetail, selectedOrder, errorMessage, cobrando, ultimo)) {
            EstadoDelDetalle.Cargando -> {
                AvoqadoBrandLoader(
                    modifier = Modifier.align(Alignment.Center),
                    size = 72.dp,
                )
            }
            is EstadoDelDetalle.Detalle -> {
                val pedido = estado.pedido
                if (vaACuentaDeTarjetas(pedido, cobrando)) {
                    com.avoqado.pos.giftcards.presentation.CuentaDeTarjetasScreen(pedido.id,onSalir={
                        viewModel.clearSelection();viewModel.invalidateAndRefresh()
                    })
                } else OrderDetailView(
                    order = pedido,
                    onCuentaActualizada = { viewModel.invalidateAndRefresh(); viewModel.selectOrder(pedido.id) },
                    onSalioSinCobrar = { viewModel.invalidateAndRefresh(); viewModel.refrescarDetalle(pedido.id) },
                    onCuentaCancelada = onCuentaCancelada,
                    onBack = null,
                    modifier = Modifier.fillMaxSize(),
                    isReimprimiendoComanda = isReimprimiendoComanda,
                    mensajeDeReimpresion = mensajeDeReimpresion,
                    onReimprimirComanda = { viewModel.reimprimirComanda(pedido.id) }.takeIf { ofreceComanda },
                    ticket = ticketDelPedido(viewModel, pedido),
                    avisoSinRed = errorMessage.takeIf { detalleDeLaCopia != null || pedido !== selectedOrder },
                    copia = copiaParaCobrar(detalleDeLaCopia, detalleSinRed),
                    onReintentarDetalle = { viewModel.refrescarDetalle(pedido.id) },
                )
            }
            is EstadoDelDetalle.Fallo -> FalloDelDetalle(estado.mensaje,
                onReintentar = { selectedOrderId?.let(viewModel::selectOrder) })
            else -> {
                // Empty state (tablet right panel)
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg),
                ) {
                    Icon(
                        Icons.Filled.Description,
                        contentDescription = null,
                        modifier = Modifier.size(48.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Selecciona una cuenta",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

// MARK: - Order Detail View

@Composable
fun OrderDetailView(
    order: OrderDetail,
    onBack: (() -> Unit)?,
    onCuentaActualizada: () -> Unit,
    onSalioSinCobrar: () -> Unit,
    onCuentaCancelada: () -> Unit,
    modifier: Modifier = Modifier,
    // Reimpresión de comanda (mostrador, Task 6) — defaults para no romper otros
    // llamadores: sin `onReimprimirComanda` la sección simplemente no se dibuja.
    isReimprimiendoComanda: Boolean = false,
    mensajeDeReimpresion: String? = null,
    onReimprimirComanda: (() -> Unit)? = null,
    /** hz:06263b22:D1: «Imprimir ticket» de la venta cobrada; null = no se ofrece (sin cobros o sin `payments:read`). */
    ticket: TicketDelPedido? = null,
    /** D12: «Sin conexión · como estaba a las HH:MM» cuando lo que se ve sale de la copia. */
    avisoSinRed: String? = null,
    /** D12: la cuenta de la copia que respalda este detalle sin red: con ella se ofrece (o no) el cobro en efectivo. */
    copia: com.avoqado.pos.orders.data.CuentaGuardada? = null,
    /** Final fix ronda 2 (menor 1): «Reintentar» del pedido armado con la copia cuando ya hay red. */
    onReintentarDetalle: () -> Unit = {},
) {
    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surface)
            .verticalScroll(rememberScrollState()),
    ) {
        // Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = AvoqadoTheme.spacing.lg,
                    end = AvoqadoTheme.spacing.lg,
                    top = AvoqadoTheme.spacing.xl,
                    bottom = AvoqadoTheme.spacing.sm,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                CircleBackButton(onClick = onBack)
                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
            }
            Text(
                text = if (order.esCuentaDeTarjetas) com.avoqado.pos.giftcards.domain.TextosDeTarjetas.NOMBRE_EN_CUENTAS else "Folio ${order.orderNumber}",
                style = MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
        }

        Column(
            modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg),
        ) {
            avisoSinRed?.let { com.avoqado.pos.customers.presentation.AvisoSinRedDeClientes(texto = it) }

            // Status section
            OrderStatusSection(order = order)

            // Items section
            if (!order.items.isNullOrEmpty()) {
                OrderItemsSection(order)
            }
            // hz:97e5caff:D4: la cuenta de una cita (lo dice el SERVIDOR). Sigue montada aunque otra caja la cobre con la ventana abierta.
            if (order.aceptaProductos != null) com.avoqado.pos.payment.presentation.CancelarProductoEncima(order, alCerrar = onSalioSinCobrar)
            if (order.aceptaProductos != null) com.avoqado.pos.payment.presentation.QuitarDescuentoEncima(order, alCerrar = onSalioSinCobrar)

            // Totals section
            OrderTotalsSection(order = order)
            // Codex código r2 #2: el resultado de una comanda se dice aunque el botón ya no se ofrezca.
            val reimprimir: (@Composable (Modifier) -> Unit)? = if (onReimprimirComanda == null && mensajeDeReimpresion == null) null else { celda ->
                ReprintComandaSection(isReimprimiendoComanda, mensajeDeReimpresion, onReimprimirComanda, celda, retenida = order.retenidaHastaLlegada == true)
            }
            // En la cuenta por cobrar, «Cobrar» es la única acción principal y la comanda va con las demás; en la que ya no, va sola abajo.
            val porCobrar = com.avoqado.pos.payment.presentation.loQueSePinta(order, abierta = false, cobroSinRed = null).acciones
            com.avoqado.pos.payment.presentation.AccionesDeCuentaAbierta(order, onCuentaActualizada, onCuentaCancelada, onSalioSinCobrar, copia, onReintentarDetalle,
                reimprimir = reimprimir)

            // Reimprimir comanda (mostrador, Task 6) — junto a los totales, a propósito: es
            // la acción de "algo salió mal con ESTA cuenta", no un dato más de la orden.
            // hz:06263b22:D1: el ticket primero (lo que la cajera busca); la comanda sólo si el negocio tiene cocina.
            if (ticket != null) ImprimirTicketSection(ticket, principal = !porCobrar)
            if (!porCobrar) reimprimir?.invoke(Modifier.fillMaxWidth())

            // Payments section
            if (!order.payments.isNullOrEmpty()) {
                OrderPaymentsSection(payments = order.payments)
            }

            // Info section
            OrderInfoSection(order = order)

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xl))
        }
    }
}

// MARK: - Status Section

@Composable
private fun OrderStatusSection(order: OrderDetail) {
    Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
        // Badge row
        Row(
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (order.pagadaConPaquete == true) PagadaConPaquete()
            else {
                OrderStatusBadge(status = order.orderStatus)
                PaymentStatusBadge(status = order.orderPaymentStatus)
            }
            // 🔴 La marca del reembolso va JUNTO al estado de pago, no en su lugar:
            // la cuenta sigue PAGADA (el reembolso no reescribe el total) y ocultar
            // eso convertiría la pantalla en una mentira distinta.
            order.refundBadgeLabel?.let { label ->
                RefundBadge(label = label)
            }
            order.orderType?.let { type ->
                OrderTypeBadge(label = type.label)
            }
        }

        // Date
        val formattedDate = formatDetailDate(order.createdAt)
        if (formattedDate.isNotEmpty()) {
            Text(
                text = formattedDate,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // Special requests
        if (!order.specialRequests.isNullOrBlank()) {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = WarningSubtleBg,
                ),
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
            ) {
                Text(
                    text = order.specialRequests,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(AvoqadoTheme.spacing.md),
                )
            }
        }
    }
}

// MARK: - Items Section

@Composable
internal fun OrderItemsSection(
    order: OrderDetail,
    /** null = el de la pantalla; sólo se pide si hay algo que se pueda cancelar. */
    cancelar: com.avoqado.pos.payment.presentation.CancelarProductoViewModel? = null,
    /** null = el de la pantalla; sólo se pide si un producto trae un descuento que entró solo. */
    quitar: com.avoqado.pos.payment.presentation.QuitarDescuentoViewModel? = null,
) {
    val items = order.items.orEmpty()
    Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
        DetailSectionHeader(title = "PRODUCTOS")

        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
            border = androidx.compose.foundation.BorderStroke(
                0.5.dp,
                MaterialTheme.colorScheme.outlineVariant,
            ),
            shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
        ) {
            Column {
                items.forEachIndexed { index, item ->
                    // hz:4e5813dd:D2: lo que la app de reparto retiró, tachado y dicho, como en Ventas.
                    val retirado = item.retirado == true
                    val colorDelRenglon = if (retirado) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(AvoqadoTheme.spacing.md),
                    ) {
                        // Item row
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Top,
                        ) {
                            // Quantity badge
                            Box(
                                modifier = Modifier
                                    .size(22.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.onSurface),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "${item.quantity}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.surface,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 10.sp,
                                )
                            }

                            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))

                            Text(
                                text = item.productName,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = colorDelRenglon,
                                modifier = Modifier.weight(1f),
                            )

                            Text(
                                text = formatMoney(item.total),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = colorDelRenglon,
                                textDecoration = TextDecoration.LineThrough.takeIf { retirado },
                            )
                        }
                        if (retirado) {
                            Text(
                                text = RETIRADO_POR_LA_APP,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 30.dp, top = 2.dp),
                            )
                        }

                        // Modifiers
                        if (!item.modifiers.isNullOrEmpty()) {
                            item.modifiers.forEach { modifier ->
                                Row(
                                    modifier = Modifier.padding(start = 30.dp, top = 2.dp),
                                ) {
                                    Text(
                                        text = "+ ${modifier.name}" + if (modifier.price > 0) " (+${formatMoney(modifier.price)})" else "",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }

                        // Notes
                        if (!item.notes.isNullOrBlank()) {
                            Row(
                                modifier = Modifier.padding(start = 30.dp, top = 2.dp),
                            ) {
                                Text(
                                    text = "Nota: ${item.notes}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontStyle = FontStyle.Italic,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        // hz:2eb4740a:D15: como en el carrito de «Cobrar», con su nombre y su importe, y se puede quitar.
                        order.automaticoDe(item.id)?.let { descuento ->
                            com.avoqado.pos.pos.presentation.cart.LineaDeRebaja(descuento.nombreParaElCliente, descuento.amount.aCentavos(),
                                Modifier.fillMaxWidth().padding(start = 30.dp, top = 2.dp))
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                com.avoqado.pos.payment.presentation.BotonQuitarDescuento(order, descuento, quitar ?: hiltViewModel())
                            }
                        }
                        if (item.sePuedeCancelar == true) com.avoqado.pos.payment.presentation.BotonCancelarProducto(
                            order, item, cancelar ?: hiltViewModel())
                    }

                    if (index < items.lastIndex) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
        }
    }
}

// MARK: - Totals Section

/**
 * IVA que la orden sumó APARTE, o null si no hay fila que mostrar (IVA por producto, plan 7, r2 R2-13). Lo dice el servidor por
 * contrato (`addedTaxAmount`); un servidor anterior (sin el campo) nunca afirma un IVA agregado.
 */
internal fun ivaAgregadoDeLaOrden(order: OrderDetail): Double? = order.addedTaxAmount?.takeIf { it > 0 }

/**
 * hz:c17d3715:D5: la propina, sólo si va dentro del Total. Al cobrar, el SERVIDOR la suma ahí; un pedido de plataforma la trae aparte, y
 * enseñarla en esa suma mentiría. Se ve siempre junto a su pago, más abajo.
 */
internal fun propinaDentroDelTotal(order: OrderDetail): Double? = order.tipAmount.takeIf { propina ->
    val sinPropina = order.subtotal + (ivaAgregadoDeLaOrden(order) ?: 0.0) - order.discountAmount +
        order.serviceChargeAmount + order.deliveryFee
    propina > 0 && kotlin.math.abs(sinPropina + propina - order.total) < 0.005
}

/**
 * hz:bdaccc8f:D2: por qué una cuenta de $800 cobra $600: lo que la clienta pagó en línea al reservar. Null sin anticipo, con la llegada
 * deshecha (0) o con un SERVIDOR viejo. Lo que falta lo dice sólo el botón «Cobrar», con su propia lectura (Codex r1 #1).
 */
internal fun importePagadoEnLinea(order: OrderDetail): String? =
    order.pagadoEnLineaCents?.takeIf { it > 0 }?.let { "-" + formatMoney(it / 100.0) }

@Composable
internal fun OrderTotalsSection(order: OrderDetail) {
    Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
        DetailSectionHeader(title = "TOTAL")

        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
            border = androidx.compose.foundation.BorderStroke(
                0.5.dp,
                MaterialTheme.colorScheme.outlineVariant,
            ),
            shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(AvoqadoTheme.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs),
            ) {
                TotalRow(label = "Subtotal", amount = formatMoney(order.subtotal))
                // D3 (IVA por producto, plan 7; r2 R2-13): sin fila de IVA en $0 ni con contrato IVA incluido. Sólo una venta que
                // cobró el IVA APARTE la muestra, con el importe que el servidor calcula por contrato.
                ivaAgregadoDeLaOrden(order)?.let { iva -> TotalRow(label = "IVA agregado", amount = formatMoney(iva)) }
                if (order.discountAmount > 0) {
                    TotalRow(label = "Descuento", amount = "-" + formatMoney(order.discountAmount))
                }
                // hz:c17d3715:D5: con el nombre del ticket y del DASHBOARD; sin él, Subtotal y Total no sumaban.
                if (order.serviceChargeAmount > 0) {
                    TotalRow(label = "Cargo por servicio", amount = formatMoney(order.serviceChargeAmount))
                }
                // hz:c17d3715:D7: bolsa y envío de Uber, con el nombre del DASHBOARD, del recibo y de la factura.
                if (order.deliveryFee > 0) {
                    TotalRow(label = "Cargos del pedido a domicilio", amount = formatMoney(order.deliveryFee))
                }
                propinaDentroDelTotal(order)?.let { TotalRow(label = "Propina", amount = formatMoney(it)) }

                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant,
                    modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.xs),
                )

                // Total (bold)
                Row(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Total",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = formatMoney(order.total),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                importePagadoEnLinea(order)?.let {
                    TotalRow(label = com.avoqado.pos.transactions.data.model.nombreDelAnticipo(order.pagadoEnLineaEtiqueta), amount = it)
                }
            }
        }
    }
}

@Composable
private fun TotalRow(label: String, amount: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = amount,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// MARK: - Reprint Comanda Section (mostrador, Task 6)

/**
 * Equivalente de mostrador al «Volver a imprimir» de Mesas
 * ([com.avoqado.pos.tables.presentation.TableOrderViewModel.reprintComandas]): antes de esto,
 * una comanda que no salía en un negocio SIN mesas se quedaba sin ningún botón que tocar.
 *
 * Va con contorno: nunca es la acción principal de la cuenta. Se deshabilita mientras corre para que un
 * doble toque no dispare dos reimpresiones y duplique el ticket de cocina.
 */
@Composable
internal fun ReprintComandaSection(
    isReimprimiendoComanda: Boolean,
    mensajeDeReimpresion: String?,
    /** null = el negocio no tiene cocina: sólo se dice el resultado de la última comanda, si lo hay. */
    onReimprimirComanda: (() -> Unit)?,
    modifier: Modifier = Modifier,
    /**
     * Ya se pagó y espera a que termine su clase (hz:a5bfc2b4:D1) o a que la clienta llegue (hz:be9ff982:D1). El papel se arma en este aparato, sin
     * preguntarle al SERVIDOR: aquí se prepararía antes de tiempo. En lugar del botón se dice; se prepara desde «Pedidos en línea».
     */
    retenida: Boolean = false,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs)) {
        if (onReimprimirComanda != null && retenida) Text(
            text = TextosPedidosEnLinea.COMANDA_RETENIDA,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        else if (onReimprimirComanda != null) SecondaryButton(
            text = if (isReimprimiendoComanda) "Reimprimiendo comanda…" else "Reimprimir comanda",
            onClick = onReimprimirComanda,
            enabled = !isReimprimiendoComanda,
            modifier = Modifier.fillMaxWidth(),
        )
        // 🔴 El mensaje se DICE, nunca se calla — es lo que evita el bug de la T3 (cantar
        // éxito sin haber impreso nada). Verde sólo cuando el texto es EXACTAMENTE el de
        // éxito; «no llevan comanda» en neutro; cualquier otra cosa (no salió, no se encontró el
        // pedido…) sale en rojo.
        mensajeDeReimpresion?.let { mensaje ->
            Text(
                text = mensaje,
                style = MaterialTheme.typography.bodySmall,
                color = when (mensaje) {
                    MENSAJE_COMANDA_REIMPRESA -> Success
                    // «No lleva comanda»: no es un error, va en neutro.
                    com.avoqado.pos.printing.data.EstadoDeComanda.SinComanda.MENSAJE -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> Error
                },
            )
        }
    }
}

// MARK: - Imprimir ticket (hz:06263b22:D1)

/** Lo que la sección del ticket necesita del ViewModel; null = no se ofrece. */
class TicketDelPedido(
    val cobros: List<OrderPaymentInfo>,
    val imprimiendo: Boolean,
    val aviso: com.avoqado.pos.transactions.data.model.ResultadoDeReimpresion?,
    val onImprimir: (paymentId: String) -> Unit,
    /** hz:d97109a2:D2: el ticket de toda la venta; null = no se ofrece (un solo cobro, una devolución…). */
    val onImprimirVenta: (() -> Unit)? = null,
)

@Composable
private fun ticketDelPedido(viewModel: OrdersViewModel, pedido: OrderDetail): TicketDelPedido? {
    val imprimiendo by viewModel.imprimiendoTicket.collectAsState()
    val aviso by viewModel.avisoDelTicket.collectAsState()
    val cobros = viewModel.cobrosConTicket(pedido).ifEmpty { return null }
    return TicketDelPedido(
        cobros, imprimiendo, aviso,
        onImprimir = { viewModel.imprimirTicket(pedido.id, it) },
        onImprimirVenta = { viewModel.imprimirTicketDeLaVenta(pedido.id) }.takeIf { viewModel.ofreceTicketDeLaVenta(pedido) },
    )
}

/**
 * El mismo ticket que Ventas › ⋮ › Imprimir, en la impresora de recibos de esta caja. Antes, en una cafetería sin cocina, el
 * único botón de imprimir del pedido era «Reimprimir comanda». Un botón por cobro, como Ventas: con uno solo dice «Imprimir
 * ticket»; pagada en partes, cada botón dice cuál («Imprimir ticket 1 · Efectivo $60.00»). El aviso pinta su TONO, como
 * Ventas: verde salió, ámbar salió sin QR o sin red (estado normal), rojo no salió.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun ImprimirTicketSection(ticket: TicketDelPedido, /** false = la cuenta sigue por cobrar: «Cobrar» es la principal. */ principal: Boolean = true) {
    Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
        // Codex código r3 #2: numerados en el orden en que se cobraron (el de «PAGOS»), para distinguir dos tarjetas del mismo importe.
        // hz:d97109a2:D2: el de toda la venta primero y solo él resaltado: es el que pide el cliente. Los de cada cobro quedan debajo.
        ticket.onImprimirVenta?.let { imprimirVenta ->
            if (principal) PrimaryButton(text = "Imprimir ticket de la venta", onClick = imprimirVenta, enabled = !ticket.imprimiendo, fullWidth = true)
            else SecondaryButton("Imprimir ticket de la venta", onClick = imprimirVenta, modifier = Modifier.fillMaxWidth(), enabled = !ticket.imprimiendo)
        }
        ticket.cobros.forEachIndexed { i, cobro ->
            val texto = if (ticket.cobros.size == 1 && ticket.onImprimirVenta == null) {
                "Imprimir ticket"
            } else {
                "Imprimir ticket ${i + 1} · ${cobro.methodLabel} ${formatMoney(cobro.amount)}"
            }
            if (ticket.onImprimirVenta != null || !principal) {
                SecondaryButton(texto, onClick = { ticket.onImprimir(cobro.id) }, modifier = Modifier.fillMaxWidth(), enabled = !ticket.imprimiendo)
            } else {
                PrimaryButton(
                    text = texto,
                    onClick = { ticket.onImprimir(cobro.id) },
                    enabled = !ticket.imprimiendo,
                    isLoading = ticket.imprimiendo && ticket.cobros.size == 1,
                    fullWidth = true,
                )
            }
        }
        // Mientras imprime se dice, en vez del aviso anterior: con varios cobros los botones sólo se apagan, y con red lenta
        // la espera llega a ~8 s (medido en la SAMSUNG con 3 s ± 1 s por respuesta).
        // hz:d97109a2:D2: va debajo de todos los botones y en la tablet quedaba bajo el borde: al tocar, la pantalla se desliza hasta él.
        // Un aviso que ya estaba (se volvió a la misma cuenta) no mueve nada.
        val aLaVista = remember { BringIntoViewRequester() }
        var imprimioAqui by remember(ticket.cobros.firstOrNull()?.id) { mutableStateOf(false) }
        LaunchedEffect(ticket.imprimiendo, ticket.aviso) {
            if (ticket.imprimiendo) imprimioAqui = true
            if (imprimioAqui) aLaVista.bringIntoView()
        }
        if (ticket.imprimiendo) {
            Text(
                text = "Imprimiendo ticket…",
                modifier = Modifier.bringIntoViewRequester(aLaVista),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else ticket.aviso?.let { aviso ->
            Text(
                text = aviso.mensaje,
                modifier = Modifier.bringIntoViewRequester(aLaVista),
                style = MaterialTheme.typography.bodySmall,
                color = when (aviso.tono) {
                    com.avoqado.pos.transactions.data.model.TonoDelAviso.EXITO -> Success
                    com.avoqado.pos.transactions.data.model.TonoDelAviso.AVISO -> Warning
                    com.avoqado.pos.transactions.data.model.TonoDelAviso.ERROR -> Error
                },
            )
        }
    }
}

// MARK: - Payments Section

@Composable
private fun OrderPaymentsSection(payments: List<OrderPaymentInfo>) {
    Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
        DetailSectionHeader(title = "PAGOS")

        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
            border = androidx.compose.foundation.BorderStroke(
                0.5.dp,
                MaterialTheme.colorScheme.outlineVariant,
            ),
            shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
        ) {
            Column {
                payments.forEachIndexed { index, payment ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(AvoqadoTheme.spacing.md),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = paymentMethodIcon(payment.method),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
                            Text(
                                text = payment.methodLabel,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = formatMoney(payment.amount),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
                            Text(
                                text = payment.timeDisplay,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        if (payment.tipAmount > 0) {
                            Text(
                                text = "+ ${formatMoney(payment.tipAmount)} propina",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 26.dp, top = 2.dp),
                            )
                        }

                        if (!payment.processedBy.isNullOrBlank()) {
                            Text(
                                text = "Procesado por: ${payment.processedBy}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 26.dp, top = 2.dp),
                            )
                        }
                    }

                    if (index < payments.lastIndex) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
        }
    }
}

// MARK: - Info Section

@Composable
private fun OrderInfoSection(order: OrderDetail) {
    Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
        DetailSectionHeader(title = "INFORMACIÓN")

        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
            border = androidx.compose.foundation.BorderStroke(
                0.5.dp,
                MaterialTheme.colorScheme.outlineVariant,
            ),
            shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(AvoqadoTheme.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
            ) {
                if (!order.staffName.isNullOrBlank()) {
                    InfoRow(label = "Atendido por", value = order.staffName)
                }
                (order.customerName?.ifBlank { null } ?: order.customerDisplayName)?.let {
                    InfoRow(label = "Cliente", value = it)
                }
                val formattedDate = formatDetailDate(order.createdAt)
                if (formattedDate.isNotEmpty()) {
                    InfoRow(label = "Fecha", value = formattedDate)
                }
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.4f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(0.6f),
        )
    }
}

// MARK: - Section Header

@Composable
private fun DetailSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = AvoqadoTheme.spacing.xs),
    )
}

// MARK: - Order Row

@Composable
private fun OrderRow(
    order: OrderSummary,
    cosa: String,
    isSelected: Boolean = false,
    /** Frescura: a qué hora se leyó del SERVIDOR esta fila (null = la copia sin red). */
    lecturaDelServidorEn: Long?,
    onClick: () -> Unit,
) {
    val diario: com.avoqado.pos.payment.presentation.CobroDeCuentaViewModel = hiltViewModel(key = "diario-cuentas-abiertas")
    val solicitudes by diario.solicitudes.collectAsState()
    val porTerminar = order.status !in listOf("CANCELLED", "DELETED") && order.orderPaymentStatus != PaymentStatus.PAID &&
        ((order.cobrosConSaldo ?: 0) >= 1 || solicitudes.any {
            it.venueId == diario.venueActual && it.orderId == order.id && it.porTerminar
        })
    // D12 · Opción D: la cuenta que abrió esta caja y su registro da por cobrada en otra (o aquí): «Cobrada en <caja>».
    // La versión del registro de la dueña es llave: el «cobrada» de otra caja la cambia y la etiqueta aparece con Pedidos ya abierto.
    val versionDelRegistro by diario.versionDelRegistro.collectAsState()
    val cobradaEn by androidx.compose.runtime.produceState<String?>(null, order.id, order.status, order.saldoPendienteCents, lecturaDelServidorEn,
        versionDelRegistro) {
        value = if (order.orderStatus.abierta) diario.textoDeLaLista(order.id, order.saldoPendienteCents, lecturaDelServidorEn) else null
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                if (isSelected) MaterialTheme.colorScheme.surfaceContainerHigh
                else Color.Transparent,
            )
            .clickable(onClick = onClick)
            .padding(vertical = AvoqadoTheme.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Status icon box
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.sm))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            val (icon, iconTint) = when {
                order.orderStatus == OrderStatus.CANCELLED || order.orderStatus == OrderStatus.DELETED -> Icons.Filled.Cancel to Error
                order.pagadaConPaquete == true || order.orderStatus == OrderStatus.COMPLETED ||
                    order.orderStatus == OrderStatus.CONFIRMED && !order.confirmadaSinPagar -> Icons.Filled.CheckCircle to Success
                else -> Icons.Filled.Schedule to Warning
            }
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = iconTint,
            )
        }

        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))

        // Order number + status
        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (order.esCuentaDeTarjetas) com.avoqado.pos.giftcards.domain.TextosDeTarjetas.NOMBRE_EN_CUENTAS else "#${order.orderNumber}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = Plurales.articulosDelPedido(order.itemCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            DeQuienEs(order, cosa)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                EstadoEnLaLista(order)
                order.refundBadgeLabel?.let { label ->
                    Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.xs))
                    // `fill = false`: la etiqueta cede el espacio sobrante en vez de
                    // empujar el total y la hora fuera de la fila en un teléfono.
                    RefundBadge(label = label, modifier = Modifier.weight(1f, fill = false))
                }
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = cobradaEn ?: if (porTerminar) com.avoqado.pos.giftcards.domain.TextosDeTarjetas.POR_TERMINAR else order.formattedTotal,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
                Text(
                    text = order.timeDisplay,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    HorizontalDivider(
        color = MaterialTheme.colorScheme.outlineVariant,
        modifier = Modifier.padding(start = 52.dp),
    )
}

// MARK: - Status Badges

/**
 * hz:15ec4b14:D20: con varias cuentas abiertas, el folio no dice cuál es de quién: «Ana López · Cita 4:30 p. m.». Si no cabe se corta el
 * nombre, nunca la hora: debajo sale la de la cuenta y se confundirían.
 */
@Composable
internal fun DeQuienEs(order: OrderSummary, cosa: String) {
    val quien = order.customerName?.trim()?.ifEmpty { null }
    val cita = order.horaDeSuCita(cosa)
    if (quien == null && cita == null) return
    Row {
        if (quien != null) Text(quien, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (cita != null) Text(if (quien != null) " · $cita" else cita, style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** hz:15ec4b14:D12: un pedido aceptado y sin pagar decía «Confirmado» con palomita verde, como si ya estuviera cobrado. */
@Composable
internal fun EstadoEnLaLista(order: OrderSummary) = when {
    order.pagadaConPaquete == true -> PagadaConPaquete()
    order.confirmadaSinPagar -> PaymentStatusBadge(status = order.orderPaymentStatus)
    else -> OrderStatusBadge(status = order.orderStatus)
}

/** hz:15ec4b14:D22: su paquete ya la pagó; «Pendiente» y «Sin pagar» pedían cobrarla otra vez. */
@Composable
private fun PagadaConPaquete() = Pildora("Pagada con paquete", PaymentPaidBg, Success)

@Composable
private fun Pildora(texto: String, fondo: Color, color: Color) = Box(
    modifier = Modifier
        .clip(RoundedCornerShape(50))
        .background(fondo)
        .padding(horizontal = 8.dp, vertical = 3.dp),
) {
    Text(text = texto, style = MaterialTheme.typography.labelSmall, color = color, fontWeight = FontWeight.Medium)
}

@Composable
private fun OrderStatusBadge(status: OrderStatus) {
    val (bgColor, textColor) = when (status) {
        OrderStatus.PENDING, OrderStatus.PREPARING -> OrderPendingBg to Warning
        OrderStatus.COMPLETED -> OrderCompletedBg to Success
        OrderStatus.CONFIRMED, OrderStatus.READY -> OrderConfirmedBg to Info
        OrderStatus.CANCELLED, OrderStatus.DELETED -> OrderCancelledBg to Error
    }
    Pildora(status.label, bgColor, textColor)
}

@Composable
private fun PaymentStatusBadge(status: PaymentStatus) {
    val (bgColor, textColor) = when (status) {
        PaymentStatus.PENDING -> PaymentPendingBg to Warning
        PaymentStatus.PARTIAL -> PaymentPartialBg to Info
        PaymentStatus.PAID -> PaymentPaidBg to Success
        PaymentStatus.REFUNDED -> OrderCancelledBg to Error
    }
    Pildora(status.label, bgColor, textColor)
}

/**
 * Reembolso — "Reembolsada" / "Reembolso parcial: $X". Mismo cuerpo que las otras
 * etiquetas de esta pantalla (píldora `RoundedCornerShape(50)`, `labelSmall`,
 * tokens del design system) para que se lea como una más y no como un parche;
 * el color es el semántico `Error`, que es el que la app ya usa para "dinero que
 * se fue" (cancelado). El texto lo decide el modelo, no la vista, para que
 * Android e iOS no puedan divergir.
 */
@Composable
private fun RefundBadge(label: String, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(OrderCancelledBg)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = Error,
            fontWeight = FontWeight.Medium,
            // En un teléfono "Reembolso parcial: $1,234.56" no cabe junto al total y
            // la hora. Se recorta la etiqueta —no los importes— porque una fila que
            // esconde el total en silencio es peor que una etiqueta con "…".
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun OrderTypeBadge(label: String) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.Medium,
        )
    }
}

// MARK: - Status Filter Row

@Composable
private fun StatusFilterRow(
    currentFilter: String?,
    onFilterSelected: (String?) -> Unit,
) {
    val fila = rememberLazyListState()
    LazyRow(
        state = fila,
        contentPadding = PaddingValues(horizontal = AvoqadoTheme.spacing.lg),
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
        modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.xs).ruedaDeLado(fila),
    ) {
        items(statusFilters) { option ->
            val isSelected = currentFilter == option.value
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(
                        if (isSelected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceVariant,
                    )
                    .clickable { onFilterSelected(option.value) }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
            ) {
                Text(
                    text = option.label,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (isSelected) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

// MARK: - Search Bar

@Composable
private fun OrderSearchBar(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = AvoqadoTheme.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Filled.Description,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )

        TextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = {
                Text(
                    "Buscar por folio...",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            singleLine = true,
            modifier = Modifier.weight(1f),
            textStyle = MaterialTheme.typography.bodyMedium,
            colors = TextFieldDefaults.colors(
                unfocusedContainerColor = Color.Transparent,
                focusedContainerColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
                focusedIndicatorColor = Color.Transparent,
            ),
        )

        if (value.isNotEmpty()) {
            IconButton(
                onClick = { onValueChange("") },
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = "Limpiar",
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

// MARK: - Empty State

@Composable
private fun OrdersEmptyState() {
    Box(
        // Desplazable aunque esté vacío: el gesto de refresco DEBE funcionar
        // justo cuando "no veo mis órdenes".
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(AvoqadoTheme.spacing.xl),
        ) {
            Icon(
                Icons.Filled.Description,
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
            Text(
                text = "No hay cuentas",
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
            Text(
                text = "No se encontraron cuentas con los filtros seleccionados",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

// MARK: - Helpers

private fun paymentMethodIcon(method: String) = when (method.uppercase()) {
    "CASH" -> Icons.Filled.Payments
    "CARD", "CREDIT_CARD", "DEBIT_CARD" -> Icons.Filled.CreditCard
    "TRANSFER" -> Icons.Filled.SwapHoriz
    else -> Icons.Filled.AttachMoney
}

private fun formatDetailDate(isoString: String): String {
    val instant = com.avoqado.pos.core.util.VenueDateTimeFormatter.parseIso(isoString) ?: return ""
    return instant.let { com.avoqado.pos.core.util.VenueTimeZone.at(it) }
        .format(detailDateOutputFormatter)
}
