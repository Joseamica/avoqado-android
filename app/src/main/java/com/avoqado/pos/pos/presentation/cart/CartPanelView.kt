package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.designsystem.components.AvoqadoDropdownMenu
import com.avoqado.pos.designsystem.components.AvoqadoAlertDialog
import com.avoqado.pos.core.domain.PlanTier
import com.avoqado.pos.designsystem.components.BarreraDeAtajos
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.AttachMoney
import androidx.compose.material.icons.automirrored.filled.CallSplit
import androidx.compose.material.icons.filled.CardGiftcard
import androidx.compose.material.icons.filled.Loyalty
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.LocalOffer
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.PersonRemove
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet
import com.avoqado.pos.designsystem.components.LocalEsEscritorio

import com.avoqado.pos.designsystem.components.PANEL_DE_BOTONES_APILADOS
import com.avoqado.pos.designsystem.components.PANEL_DE_DOS_MITADES
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoAdaptiveSizeClass
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.DiscountText
import com.avoqado.pos.designsystem.theme.Warning
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.presentation.product.FotoConRespaldo
import com.avoqado.pos.pos.presentation.product.inicialesDeTile
import com.avoqado.pos.referrals.presentation.ReferralCaptureSection
import com.avoqado.pos.referrals.presentation.ReferralCaptureUiState
import com.avoqado.pos.tables.presentation.FULFILLMENT_OPTIONS
import com.avoqado.pos.tables.presentation.PastillaDeTipo

/** Por qué «Dividir cuenta» sale en gris (fase 2, Codex r3 #4): con un premio combo, «El premio combo se cobra en un solo pago». null = se puede. */
internal fun motivoSinDividir(s: CartState): String? =
    if (s.comboQueAplica) com.avoqado.pos.pos.data.model.COMBO_UN_SOLO_PAGO else null

/** hz:0dc01bdd:D3: el tipo de pedido de la venta, a la vista como botón, con su menú. */
@Composable
internal fun SelectorDeTipo(orderType: String, onOrderTypeChange: (String) -> Unit) {
    var abierto by remember { mutableStateOf(false) }
    Box {
        PastillaDeTipo(orderType) { abierto = true }
        if (abierto) BarreraDeAtajos()   // menú abierto: F12 espera
        AvoqadoDropdownMenu(expanded = abierto, onDismissRequest = { abierto = false }) {
            FULFILLMENT_OPTIONS.forEach { (codigo, texto) ->
                DropdownMenuItem(text = { Text(texto) }, onClick = { abierto = false; onOrderTypeChange(codigo) })
            }
        }
    }
}

/**
 * hz:0dc01bdd:D3: el tipo ANTES del primer producto («para llevar» es lo primero que dice el cliente). En el carrito vacío, y en la pantalla de
 * Cobrar del teléfono. Ahí se queda también con productos: al quitarse, la lista brincaba y el segundo toque caía en otro producto (N86, 26-dic).
 */
@Composable
internal fun TipoDeLaVenta(orderType: String, seOfrece: Boolean, modifier: Modifier = Modifier, onOrderTypeChange: (String) -> Unit) {
    if (seOfrece) Box(modifier.fillMaxWidth().padding(horizontal = AvoqadoTheme.spacing.lg)) { SelectorDeTipo(orderType, onOrderTypeChange) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CartPanelView(
    cartState: CartState,
    onItemTap: (CartItem) -> Unit = {},
    onCharge: () -> Unit,
    onClearCart: () -> Unit,
    onSaveCart: () -> Unit = {},
    onAddCustomAmount: () -> Unit = {},
    onTarjetaDeRegalo: (() -> Unit)? = null,
    /** D39 (atajo): «Usar puntos» en el menú ⋯; null = no se ofrece (sin lealtad en el plan). */
    onUsarPuntos: (() -> Unit)? = null,
    onRemoveItem: (String) -> Unit = {},
    /** hz:310453f8:D2: «Quitaste Jamón · Deshacer»; null = nada que deshacer. SIN default, por la misma lección que [onSplitPayment]. */
    deshacerVales: DeshacerVales?,
    onDeshacerVales: () -> Unit,
    /**
     * Abre los descuentos de la CUENTA COMPLETA desde el carrito — el
     * equivalente del "Review sale → Add discount" de Square (founder,
     * 2026-09-01: los descuentos de orden sólo se alcanzaban por la pestaña
     * Shortcuts y nadie los encontraba).
     *
     * 🔴 SIN default, por la misma lección que `onSplitBill`: con `= {}` el
     * carrito de teléfono no lo pasaría y el renglón se dibujaría muerto.
     */
    onDiscountTap: () -> Unit,
    customerName: String? = null,
    customerId: String? = null,
    onCustomerTap: () -> Unit = {},
    /**
     * «Quitar cliente» del menú del cliente. SIN default, por la misma lección que
     * [onSplitPayment]: con `= {}` el carrito de teléfono dibujaría la opción muerta.
     */
    onCustomerRemove: () -> Unit,
    /** false con una venta a medio cobrar: el cliente ya quedó en su orden y «Quitar» se ve apagado. */
    clienteQuitable: Boolean = true,
    /** «3 de 10 sellos» junto al nombre; null = no se dice nada. */
    sellosDelCliente: String? = null,
    staffName: String = cartState.selectedStaffName,
    onStaffTap: () -> Unit = {},
    /** hz:23ae0a89:D3: «Sucursal: Norte» bajo «Vendiendo»; null = la persona sólo tiene una. SIN default, por la misma lección que [onSplitPayment]. */
    sucursal: String?,
    /**
     * "Dividir cuenta" del menú de sección.
     *
     * 🔴 SIN default a propósito. Con `= {}`, el carrito de teléfono
     * (`IPhoneCartSheet`) simplemente no lo pasaba: el renglón se dibujaba en el
     * menú y **no hacía absolutamente nada** en pantallas de teléfono, mientras
     * en tablet sí funcionaba. Encontrado en device real, 2026-08-16. Un
     * callback que dispara una acción visible no lleva default: que el
     * compilador cace al siguiente que lo olvide.
     */
    onSplitPayment: () -> Unit,
    /**
     * Quita el premio de cartilla de la venta. SIN default, por la misma lección que
     * [onSplitPayment]: con `= {}` la X del carrito de teléfono quedaría muerta.
     */
    onRemoveStampReward: () -> Unit,
    /** false con una venta a medio cobrar: el premio ya quedó en su orden y no se quita (sin X). */
    premioEditable: Boolean = true,
    /** Fase 2 (hz:ca384958:D3): «Agregar …» y «Usar sin …» del premio combo. null = no se ofrecen (como hoy). */
    accionesDelCombo: AccionesDelCombo? = null,
    /** D2: por qué el descuento del cliente no está (o no alcanza); null = nada que decir. */
    avisoDescuentoDelCliente: AvisoDescuentoDelCliente?,
    /** D2: «Quitar» de la línea del descuento del cliente. SIN default, por la misma lección que [onSplitPayment]. */
    onQuitarDescuentoDelCliente: () -> Unit,
    /** D2: el botón del aviso («Pedir autorización» o «Usar el de <Nombre>»). SIN default, igual. */
    onAccionDescuentoDelCliente: (AvisoDescuentoDelCliente.Accion) -> Unit,
    /** hz:0e9fdf20:D1: los avisos de su cita de hoy, fijos sobre los botones. SIN default, por la misma lección que [onSplitPayment]. */
    anticiposDelCliente: @Composable () -> Unit,
    /** hz:797e1cc9:D2: «🎁 1 premio por cobrar» bajo el nombre; null = no se ofrece. SIN default, por la misma lección que [onSplitPayment]. */
    premioPorVer: PremioPorVer?,
    /** El tipo de pedido de la venta (header de la sección, antes fija). */
    onOrderTypeChange: (String) -> Unit = {},
    /** hz:0dc01bdd:D3: el tipo se elige también antes del primer producto (giros de comida). SIN default, por la misma lección que [onSplitPayment]. */
    conTipoSinProductos: Boolean,
    // Referral capture (Plan 5B) — optional, the cart still works without it.
    referralCode: String = "",
    referralUiState: ReferralCaptureUiState = ReferralCaptureUiState.Idle,
    customerSelectedForReferral: Boolean = customerName != null,
    onReferralCodeChange: (String) -> Unit = {},
    onValidateReferral: () -> Unit = {},
    onClearReferral: () -> Unit = {},
    // Plan gate (REFERRAL_PROGRAM, Pro). Default true = fail-open.
    referralPlanAllowed: Boolean = true,
    referralPlanLabel: String = "Pro",
    referralPlanTier: PlanTier? = null,
    primaryActionLabel: String? = null,
    /** false mientras se emite un vale (Codex final #3): el botón dice «Emitiendo vale…» y no se toca. */
    primaryActionEnabled: Boolean = true,
    /** Atajo de teclado de Cobrar en el POS de Windows («F12»); null = sin etiqueta. */
    teclaCobrar: String? = null,
) {
    val useDenseTabletLayout = AvoqadoTheme.adaptive.sizeClass != AvoqadoAdaptiveSizeClass.Compact
    val sectionOuterPadding = if (useDenseTabletLayout) AvoqadoTheme.spacing.md else AvoqadoTheme.spacing.lg
    val sectionInnerPadding = if (useDenseTabletLayout) AvoqadoTheme.spacing.md else AvoqadoTheme.spacing.lg
    var showCartOptions by remember { mutableStateOf(false) }
    var showSectionMenu by remember { mutableStateOf(false) }
    // hz:6944c202:D2: con la tablet acostada, el teclado no dejaba lugar para el campo del código. Mientras se escribe, el encabezado del
    // cliente le cede el suyo.
    var escribiendoCodigo by remember { mutableStateOf(false) }
    val teclado = WindowInsets.ime
    val densidad = LocalDensity.current
    val sinEncabezado by remember(teclado, densidad) { derivedStateOf { escribiendoCodigo && teclado.getBottom(densidad) > 0 } }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                // 🔴 El panel nacía en y=0 y la barra de estado (31px en la D3)
                // se comía los toques: "Agregar cliente" quedaba 100%
                // inaccesible y el menú "..." perdía un tercio de su área.
                // El panel izquierdo sí respetaba el margen, así que el defecto
                // sólo se veía de este lado. Medido en hardware el 2026-07-28.
                .windowInsetsPadding(WindowInsets.statusBars),
        ) {
            if (!sinEncabezado) {
                // Customer Header (matching iOS: "Agregar cliente" + ... menu)
                CustomerHeader(
                    itemCount = cartState.itemCount,
                    hasItems = !cartState.isEmpty,
                    customerName = customerName,
                    onCustomerTap = onCustomerTap,
                    onCustomerRemove = onCustomerRemove,
                    clienteQuitable = clienteQuitable,
                    sellosDelCliente = sellosDelCliente,
                    premioPorVer = premioPorVer,
                    staffName = staffName,
                    onStaffTap = onStaffTap,
                    sucursal = sucursal,
                    useDenseTabletLayout = useDenseTabletLayout,
                    onMenuTap = { showCartOptions = true },
                )

                HorizontalDivider()

                // Membresías: redeem a prepaid credit at checkout (only shows if any)
                if (customerId != null) {
                    CartCreditsCard(customerId = customerId)
                }
            }

            // Cart Content
            if (cartState.isEmpty) {
                TipoDeLaVenta(cartState.orderType, conTipoSinProductos, Modifier.padding(vertical = AvoqadoTheme.spacing.sm), onOrderTypeChange)
                // Empty state with cart icon (matching iOS)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        Icons.Filled.ShoppingCart,
                        contentDescription = null,
                        modifier = Modifier.size(48.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                    Text(
                        text = "El carrito está vacío",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                deshacerVales?.let { FranjaDeshacerVales(it.texto, onDeshacerVales) }
                FranjaDeAnticipos(anticiposDelCliente)
            } else {
                // Scrollable cart items
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                ) {
                    // Sección del cumplimiento («En el local») with border (matching iOS)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(sectionOuterPadding)
                            .border(
                                width = 1.dp,
                                color = MaterialTheme.colorScheme.outlineVariant,
                                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
                            )
                            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg)),
                    ) {
                        // Section header
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                // La pastilla ya mide lo que un dedo (48 dp): sin aire de más, el encabezado no le quita lugar a los productos.
                                .padding(horizontal = sectionInnerPadding, vertical = AvoqadoTheme.spacing.xs),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // Square: el título de la sección ES el selector del tipo de pedido.
                            SelectorDeTipo(cartState.orderType, onOrderTypeChange)
                            Box {
                                Icon(
                                    Icons.Filled.MoreHoriz,
                                    contentDescription = "Opciones de sección",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .size(20.dp)
                                        .clickable { showSectionMenu = true },
                                )
                                if (showSectionMenu) BarreraDeAtajos()   // menú abierto: F12 espera
                                AvoqadoDropdownMenu(
                                    expanded = showSectionMenu,
                                    onDismissRequest = { showSectionMenu = false },
                                ) {
                                    val sinDividir = motivoSinDividir(cartState)
                                    DropdownMenuItem(
                                        text = {
                                            Column {
                                                Text("Dividir cuenta")
                                                sinDividir?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                                            }
                                        },
                                        enabled = motivoSinDividir(cartState) == null,
                                        leadingIcon = {
                                            Icon(
                                                Icons.AutoMirrored.Filled.CallSplit,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        },
                                        onClick = {
                                            showSectionMenu = false
                                            onSplitPayment()
                                        },
                                    )
                                }
                            }
                        }

                        // Cart items
                        cartState.items.forEach { item ->
                            key(item.id) {
                                CartItemRow(
                                    item = item,
                                    // Una línea de promoción no se edita suelta
                                    // (cantidad, cortesía y precio los decide el
                                    // combo). Se quita completa, deslizando.
                                    // La de un vale (candado) abre su propia ventana.
                                    onClick = {
                                        if ((!item.locked || item.areaTicketId != null) && !item.isPromotionLine) onItemTap(item)
                                    },
                                    onDelete = { onRemoveItem(item.id) },
                                    useDenseTabletLayout = useDenseTabletLayout,
                                )
                            }
                        }

                        // "Agregar descuento" link — descuentos de la CUENTA
                        // completa (patrón de Square: el descuento de venta se
                        // aplica desde el resumen, no desde un artículo).
                        Text(
                            text = cartState.orderDiscount?.let { "Descuento (${it.name})" }
                                ?: "Agregar descuento",
                            style = if (useDenseTabletLayout) {
                                MaterialTheme.typography.bodySmall
                            } else {
                                MaterialTheme.typography.bodyMedium
                            },
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .clickable { onDiscountTap() }
                                .padding(
                                    horizontal = sectionInnerPadding,
                                    vertical = sectionInnerPadding,
                                ),
                        )
                    }

                    // Discount rows (matching iOS: per-discount display)
                    //
                    // 🔴 Van SEPARADOS y cada uno con su propio monto. Antes esta
                    // fila era la única y pintaba `discountCents` —que hoy incluye
                    // los de línea— bajo el nombre del descuento de ORDEN: con los
                    // dos aplicados, el de artículo salía atribuido al equivocado. Y
                    // sin descuento de orden no se pintaba NADA, así que un
                    // descuento por artículo era invisible en el carrito aunque sí
                    // se cobrara.
                    if (cartState.descuentoDeProductosMostradoCents > 0) {
                        SummaryAmountRow(
                            name = "Descuentos por producto",
                            amount = "-${cartState.itemDiscountDisplay}",
                            useDenseTabletLayout = useDenseTabletLayout,
                        )
                    }

                    // D19: bajo su «Compra mínima» el descuento sigue a la vista, sin monto y con lo que falta (vuelve solo al llegar).
                    val faltaParaElMinimo = cartState.faltaParaElMinimoDeCuentaCents
                    if ((cartState.orderDiscountCents > 0 || faltaParaElMinimo > 0) && cartState.orderDiscount != null) {
                        DiscountItemRow(
                            name = cartState.orderDiscount.name,
                            displayValue = cartState.orderDiscount.displayValue,
                            amount = "-${cartState.orderDiscountDisplay}",
                            faltante = faltaParaElMinimo.takeIf { it > 0 }?.let {
                                com.avoqado.pos.pos.data.model.textoDeCompraMinima(cartState.orderDiscount, it)
                            },
                            useDenseTabletLayout = useDenseTabletLayout,
                            // D2: el del cliente lleva «Quitar» en su propia línea (vale para esta venta y este cliente). Con
                            // una venta a medio cobrar (`premioEditable` false) su orden ya lo lleva: sin botón, como el premio.
                            onQuitar = onQuitarDescuentoDelCliente.takeIf { cartState.descuentoEsDelCliente && premioEditable },
                        )
                    }

                    // 🔴 El premio de cartilla, como descuento de la cuenta ANTES de cobrar (Square,
                    // Toast): el cajero y el cliente ven lo mismo que se va a cobrar. El monto es
                    // un estimado; al cobrar manda el que confirma el servidor.
                    cartState.pendingStampReward?.let { premio ->
                        // Rumbo A (hz:ca384958:D3): el combo pinta lo que contestó el SERVIDOR; «Quitar premio» siempre, también calculando.
                        val calculando = accionesDelCombo?.calculando == true
                        val fallo = cartState.cotizacionVigente?.fallo
                        PremioDeCartillaRow(
                            etiqueta = premio.etiqueta,
                            // Tarjeta de sellos fase 1: sin la pieza que regala, en vez del monto dice qué agregar.
                            faltante = cartState.faltanteDelPremio ?: com.avoqado.pos.loyalty.data.avisoDelCombo(cartState, calculando),
                            monto = when {
                                !cartState.premioAplica -> "No aplica a esta venta"
                                calculando -> com.avoqado.pos.loyalty.data.COMBO_CALCULANDO
                                cartState.stampRewardCents > 0 || cartState.desgloseDelCombo != null -> "-${cartState.stampRewardDisplay}"
                                else -> "Se calcula al cobrar"
                            },
                            onQuitar = onRemoveStampReward.takeIf { premioEditable },
                            useDenseTabletLayout = useDenseTabletLayout,
                            // Codex rumbo A r2 #7: «sin Limonada» con «Usar sin …», o lo que el SERVIDOR confirmó que regala el combo completo.
                            sinPartes = cartState.textoSinPartes ?: cartState.textoDelRegalo,
                            acciones = accionesDelCombo?.takeIf { premioEditable && !calculando && (fallo != null || cartState.comboPorDecidir != null) },
                            usarSinEtiqueta = cartState.usarSinEtiqueta,
                            conReintentar = fallo != null,
                        )
                    }

                    // D2: el aviso del descuento del cliente (sin permiso, otro descuento, combo, tope o sin red), bajo los descuentos.
                    avisoDescuentoDelCliente?.let { aviso ->
                        AvisoDelClienteRow(aviso.texto, aviso.boton) { aviso.accion?.let(onAccionDescuentoDelCliente) }
                    }

                    // Referral capture (Plan 5B) — placed after the discount/tax
                    // rows so it sits visually between the line items and the
                    // total / Cobrar action.
                    ReferralCaptureSection(
                        code = referralCode,
                        uiState = referralUiState,
                        customerSelected = customerSelectedForReferral,
                        onCodeChange = onReferralCodeChange,
                        onValidate = onValidateReferral,
                        onClear = onClearReferral,
                        planAllowsReferrals = referralPlanAllowed,
                        planLabel = referralPlanLabel,
                        planTier = referralPlanTier,
                        descuentoEnLaCuenta = cartState.orderDiscount?.source == REFERRAL_DISCOUNT_SOURCE && cartState.orderDiscountCents > 0,
                        onEscribiendo = { escribiendoCodigo = it },
                        modifier = Modifier.padding(
                            horizontal = AvoqadoTheme.spacing.xl,
                            vertical = AvoqadoTheme.spacing.md,
                        ),
                    )
                }

                // Bottom action buttons
                deshacerVales?.let { FranjaDeshacerVales(it.texto, onDeshacerVales) }
                FranjaDeAnticipos(anticiposDelCliente)
                HorizontalDivider()

                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val apilados = maxWidth < PANEL_DE_BOTONES_APILADOS // «Cobrar» se queda abajo, donde siempre
                    val aLaMitad = useDenseTabletLayout && maxWidth >= PANEL_DE_DOS_MITADES
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AvoqadoTheme.spacing.xl)
                            .padding(vertical = AvoqadoTheme.spacing.xl),
                        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
                        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                        maxItemsInEachRow = if (apilados) 1 else 2,
                    ) {
                        // "Guardar carrito" button (outlined). En un panel angosto, a la mitad, «Cobrar $800.00» se partía: ahí toma lo que sobra, como en Mesas (hz:0dc01bdd:D13).
                        OutlinedButton(
                            onClick = onSaveCart,
                            enabled = cartState.items.none { it.locked },
                            modifier = (if (aLaMitad || apilados) Modifier.weight(1f) else Modifier).heightIn(min = AvoqadoTheme.dimensions.buttonLarge),
                            shape = RoundedCornerShape(50),
                            contentPadding = if (aLaMitad) ButtonDefaults.ContentPadding else PaddingValues(horizontal = AvoqadoTheme.spacing.lg),
                        ) {
                            Text(
                                text = "Guardar carrito",
                                style = if (useDenseTabletLayout) {
                                    MaterialTheme.typography.bodyMedium
                                } else {
                                    MaterialTheme.typography.titleSmall
                                },
                            )
                        }

                        // "Cobrar" button (filled)
                        PrimaryButton(
                            text = primaryActionLabel ?: "Cobrar ${cartState.totalDisplay}",
                            onClick = onCharge,
                            modifier = Modifier.weight(1f),
                            enabled = primaryActionEnabled,
                            tecla = teclaCobrar,
                            horizontalPadding = if (aLaMitad) AvoqadoTheme.adaptive.primaryButtonHorizontalPadding else AvoqadoTheme.spacing.md,
                        )
                    }
                }
            }
        }

        // Cart options overlay
        if (showCartOptions) {
            CartOptionsSheet(
                hasItems = !cartState.isEmpty,
                onDismiss = { showCartOptions = false },
                onClearCart = {
                    onClearCart()
                    showCartOptions = false
                },
                onAddCustomAmount = {
                    onAddCustomAmount()
                    showCartOptions = false
                },
                onTarjetaDeRegalo = onTarjetaDeRegalo?.let { abrir -> {
                    showCartOptions = false
                    abrir()
                } },
                onUsarPuntos = onUsarPuntos?.let { abrir -> {
                    showCartOptions = false
                    abrir()
                } },
            )
        }
    }
}

// MARK: - Customer Header

/** hz:797e1cc9:D2: el premio de sellos de la clienta elegida por nombre. Tocarlo abre el mismo aviso que el escaneo. */
class PremioPorVer(val texto: String, val onVer: () -> Unit)

@Composable
private fun PremioPorVerRow(premio: PremioPorVer) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = premio.onVer)
            .padding(horizontal = AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = premio.texto,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f, fill = false),
        )
        Text(
            text = "Ver",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            textDecoration = TextDecoration.Underline,
        )
    }
}

@Composable
private fun CustomerHeader(
    itemCount: Int,
    hasItems: Boolean,
    customerName: String? = null,
    onCustomerTap: () -> Unit,
    onCustomerRemove: () -> Unit,
    clienteQuitable: Boolean,
    sellosDelCliente: String?,
    premioPorVer: PremioPorVer?,
    staffName: String,
    onStaffTap: () -> Unit,
    sucursal: String?,
    useDenseTabletLayout: Boolean = false,
    onMenuTap: () -> Unit,
) {
    var showCustomerMenu by remember { mutableStateOf(false) }

    // 🔴 Cliente y «Vendiendo» van en DOS renglones de dedo completo (≥ 44 dp) y separados.
    // Antes el nombre era sólo el texto y la píldora de 4 dp quedaba pegada debajo: con dedos
    // grandes el toque a «Cambiar cliente» abría el selector de vendedor (founder, 23-oct).
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = AvoqadoTheme.spacing.xl,
                vertical = if (useDenseTabletLayout) AvoqadoTheme.spacing.sm else AvoqadoTheme.spacing.md,
            ),
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                        .clickable {
                            if (customerName == null) onCustomerTap() else showCustomerMenu = true
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                ) {
                    Icon(
                        if (customerName == null) Icons.Filled.PersonAdd else Icons.Filled.Person,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = customerName ?: "Agregar cliente",
                        style = if (useDenseTabletLayout) {
                            MaterialTheme.typography.titleSmall
                        } else {
                            MaterialTheme.typography.titleMedium
                        },
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        textDecoration = if (customerName == null) TextDecoration.Underline else null,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (customerName != null) {
                        Icon(
                            Icons.Filled.ArrowDropDown,
                            contentDescription = "Opciones del cliente",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        // Sin peso a propósito: si el nombre es largo se recorta el nombre, no los sellos.
                        sellosDelCliente?.let {
                            Text(
                                text = it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }
                }
                if (showCustomerMenu) BarreraDeAtajos()   // menú abierto: F12 espera
                AvoqadoDropdownMenu(
                    expanded = showCustomerMenu,
                    onDismissRequest = { showCustomerMenu = false },
                ) {
                    DropdownMenuItem(
                        text = { Text("Cambiar cliente") },
                        leadingIcon = { Icon(Icons.Filled.Person, contentDescription = null) },
                        onClick = {
                            showCustomerMenu = false
                            onCustomerTap()
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(
                                    "Quitar cliente",
                                    color = if (clienteQuitable) MaterialTheme.colorScheme.error else Color.Unspecified,
                                )
                                if (!clienteQuitable) {
                                    Text(
                                        "La venta ya se está cobrando con este cliente",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        },
                        leadingIcon = { Icon(Icons.Filled.PersonRemove, contentDescription = null) },
                        enabled = clienteQuitable,
                        onClick = {
                            showCustomerMenu = false
                            onCustomerRemove()
                        },
                    )
                }
            }

            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))

            // Three dots menu button (matching iOS: circle with gray bg)
            Box(
                modifier = Modifier
                    .size(if (useDenseTabletLayout) 40.dp else 44.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable(onClick = onMenuTap),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.MoreHoriz,
                    contentDescription = "Mas opciones",
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        premioPorVer?.let { PremioPorVerRow(it) }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
        ) {
            Row(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .heightIn(min = 44.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(MaterialTheme.colorScheme.secondaryContainer)
                    .clickable(onClick = onStaffTap)
                    .padding(horizontal = AvoqadoTheme.spacing.md),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs),
            ) {
                Icon(
                    Icons.Filled.Person,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Text(
                    text = "Vendiendo: $staffName",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Icon(
                    Icons.Filled.ArrowDropDown,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            if (hasItems) {
                Text(
                    text = "$itemCount producto${if (itemCount == 1) "" else "s"}",
                    style = if (useDenseTabletLayout) {
                        MaterialTheme.typography.bodySmall
                    } else {
                        MaterialTheme.typography.bodyMedium
                    },
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
            }
        }

        sucursal?.let {
            Text(
                text = "Sucursal: $it",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// MARK: - Cart Item Row (matching iOS: 60dp thumbnail, image, indicators, strikethrough)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CartItemRow(
    item: CartItem,
    onClick: () -> Unit,
    onDelete: () -> Unit,
    useDenseTabletLayout: Boolean = false,
) {
    val dismissState = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            if (value == SwipeToDismissBoxValue.EndToStart) onDelete()
            // La fila nunca se da por barrida: si el producto salió, se va con su renglón. Si no salió (el combo o el vale
            // preguntan antes; lo que falta de una venta a medio cobrar no se quita, hz:427d8cf9:D4), vuelve a su lugar en vez
            // de quedarse fuera de pantalla con el producto todavía en el carrito.
            false
        },
    )
    SwipeToDismissBox(
        state = dismissState,
        enableDismissFromStartToEnd = false,
        enableDismissFromEndToStart = true,
        backgroundContent = {
            val progress = dismissState.progress.coerceIn(0f, 1f)
            val bgAlpha = (progress * 1.4f).coerceIn(0.25f, 1f)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xFFE53935).copy(alpha = bgAlpha))
                    .padding(horizontal = AvoqadoTheme.spacing.xl),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Icon(
                    Icons.Filled.Delete,
                    contentDescription = "Quitar",
                    tint = Color.White,
                )
            }
        },
    ) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .clickable(onClick = onClick)
            .padding(
                horizontal = AvoqadoTheme.spacing.lg,
                vertical = if (useDenseTabletLayout) AvoqadoTheme.spacing.sm else AvoqadoTheme.spacing.md,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Product thumbnail (60dp matching iOS, with image or color bg + initials)
        val bgColor = item.colorHex?.let { hex ->
            try {
                Color(android.graphics.Color.parseColor(if (hex.startsWith("#")) hex else "#$hex"))
            } catch (_: Exception) {
                MaterialTheme.colorScheme.surfaceVariant
            }
        } ?: MaterialTheme.colorScheme.surfaceVariant

        // Las mismas iniciales que la tarjeta del producto (`Product.initials` de iOS): «Latte» → «LA».
        val initials = inicialesDeTile(item.name)

        Box(
            modifier = Modifier
                .size(if (useDenseTabletLayout) 52.dp else 60.dp)
                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md)),
        ) {
            // D6 (2-nov): si la foto no carga (o mientras carga), el color con las iniciales, como iOS
            // (`.failure, .empty → colorBackground`, sin indicador). Antes quedaba un hueco.
            FotoConRespaldo(
                url = item.imageUrl,
                contentDescription = item.name,
                colorDelIndicador = null,
                modifier = Modifier.matchParentSize(),
            ) {
                // Color background with initials
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(bgColor),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = initials,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = if (item.colorHex != null) Color.White
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Cortesia overlay on thumbnail (matching iOS: green semi-transparent)
            if (item.isCortesia) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF34C759).copy(alpha = 0.3f)),
                )
            }
        }

        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))

        // Item info
        Column(modifier = Modifier.weight(1f)) {
            // Name + badges row (matching iOS: name, cortesia badge, note icon, price adj icon)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xxs),
            ) {
                Text(
                    text = item.name,
                    style = if (useDenseTabletLayout) {
                        MaterialTheme.typography.bodySmall
                    } else {
                        MaterialTheme.typography.titleSmall
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (item.isCortesia) {
                    Text(
                        text = "Cortesía",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        modifier = Modifier
                            .background(
                                Color(0xFF34C759),
                                RoundedCornerShape(4.dp),
                            )
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                }
                // Note indicator icon (matching iOS)
                if (!item.itemNote.isNullOrEmpty()) {
                    Icon(
                        Icons.Filled.Edit,
                        contentDescription = "Tiene nota",
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // Price adjustment indicator icon (matching iOS)
                if (item.priceAdjustment != null) {
                    Icon(
                        Icons.Filled.AttachMoney,
                        contentDescription = "Precio ajustado",
                        modifier = Modifier.size(14.dp),
                        tint = Color(0xFFFF9500),
                    )
                }
            }

            // Venta por peso: "0.435 kg × $420.00/kg" bajo el nombre.
            item.weightSummary?.let { summary ->
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // Detalle de la línea que viene de un vale: "QA Cremería · Vale
            // 9998136081 · 0.435 kg". El CartViewModel ya lo armaba y la fila
            // nunca lo pintaba, así que en la Caja el jamón aparecía como
            // "QA Jamón por kg $104.40" — sin peso que cotejar contra el papel
            // y sin señal de que la línea venía bloqueada por un vale.
            item.subtitle?.takeIf { it.isNotBlank() }?.let { detail ->
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (item.locked) {
                Icon(
                    imageVector = Icons.Filled.Lock,
                    contentDescription = "Precio fijado por el vale",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
            }

            // Sin cortarlos: aquí se quita al primer toque, y dos iguales sólo se distinguen por sus extras (hz:2eb4740a:D14).
            item.modifiersSummaryEnCaja?.let { summary ->
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // hz:3d4be3d8:D3: el descuento que se puso solo. El precio de la derecha sigue bruto y la resta va junto al total.
            LineaDelAutomatico(item)

            // Item note preview (matching iOS: warning color)
            item.itemNote?.let { note ->
                if (note.isNotEmpty()) {
                    Text(
                        text = "Nota: $note",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFFF9500),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // Quantity (matching iOS: "x N" only if > 1)
        if (item.quantity > 1) {
            Text(
                text = "\u00D7 ${item.quantity}",
                style = if (useDenseTabletLayout) {
                    MaterialTheme.typography.bodySmall
                } else {
                    MaterialTheme.typography.bodyMedium
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.sm),
            )
        }

        // Price column (matching iOS: strikethrough if cortesia, modifiers price)
        Column(horizontalAlignment = Alignment.End) {
            Text(
                // BRUTO: el descuento de la línea se muestra en su propio renglón
                // junto al total (ver las filas de descuento arriba), no rebajando
                // el precio aquí — si no, se vería restado dos veces.
                text = formatMoney(item.grossPrice / 100.0),
                style = if (useDenseTabletLayout) {
                    MaterialTheme.typography.bodySmall
                } else {
                    MaterialTheme.typography.bodyMedium
                },
                color = if (item.isCortesia) Color(0xFF34C759)
                else MaterialTheme.colorScheme.onSurface,
                textDecoration = if (item.isCortesia) TextDecoration.LineThrough else null,
            )
            // Modifiers price breakdown (matching iOS: "+$X.XX")
            if (item.modifiersPrice > 0) {
                Text(
                    text = "+${formatMoney(item.modifiersPrice / 100.0)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // D9 (20-nov): en Windows, con mouse, deslizar no se adivina y un combo sólo se quitaba así. El botón hace lo
        // mismo que deslizar (el mismo `onDelete`: un combo pide confirmar). En ANDROID no se pinta: ahí se desliza.
        if (LocalEsEscritorio.current) {
            IconButton(
                onClick = onDelete,
                modifier = Modifier.size(if (useDenseTabletLayout) 32.dp else 36.dp),
            ) {
                Icon(
                    Icons.Filled.Delete,
                    contentDescription = "Quitar del carrito",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(if (useDenseTabletLayout) 18.dp else 20.dp),
                )
            }
        }
    }
    }
}

// MARK: - Discount Item Row (matching iOS: icon box + info + amount)

@Composable
private fun DiscountItemRow(
    name: String,
    displayValue: String,
    amount: String,
    useDenseTabletLayout: Boolean = false,
    /** D2: «Quitar» (sólo el descuento del cliente lo trae); null = sin botón, como siempre. */
    onQuitar: (() -> Unit)? = null,
    /** D19: «Compra mínima $500.00 · faltan $300.00»: va EN LUGAR del monto, en ámbar bajo el nombre (no es un error). */
    faltante: String? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = AvoqadoTheme.spacing.xl,
                vertical = if (useDenseTabletLayout) AvoqadoTheme.spacing.sm else AvoqadoTheme.spacing.md,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
    ) {
        // Icon box (matching iOS: gray rounded rect with tag icon)
        Box(
            modifier = Modifier
                .size(if (useDenseTabletLayout) 44.dp else 48.dp)
                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                .background(MaterialTheme.colorScheme.outlineVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.LocalOffer,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(if (useDenseTabletLayout) 18.dp else 20.dp),
            )
        }

        // Discount info
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "$name ($displayValue)",
                style = if (useDenseTabletLayout) {
                    MaterialTheme.typography.bodySmall
                } else {
                    MaterialTheme.typography.bodyMedium
                },
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (faltante != null) {
                Text(text = faltante, style = MaterialTheme.typography.bodySmall, color = Warning)
            }
        }

        // Discount amount
        if (faltante == null) {
            Text(
                text = amount,
                style = if (useDenseTabletLayout) {
                    MaterialTheme.typography.bodySmall
                } else {
                    MaterialTheme.typography.bodyMedium
                },
                color = DiscountText,
            )
        }
        // TextButton ya respeta el área táctil mínima de 48dp (igual que la línea del descuento del cliente de la TPV).
        if (onQuitar != null) {
            TextButton(onClick = onQuitar) { Text("Quitar") }
        }
    }
}

/**
 * D2: por qué el descuento que el negocio le asignó al cliente no está (o ya no alcanza) en la cuenta. Ámbar, nunca rojo: no es un
 * error, es algo que la cajera puede resolver con el botón (o quitando el descuento). También el anticipo de su cita (hz:0e9fdf20:D1).
 */
@Composable
internal fun AvisoDelClienteRow(texto: String, boton: String?, onBoton: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AvoqadoTheme.spacing.xl, vertical = AvoqadoTheme.spacing.sm)
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
            .background(Warning.copy(alpha = 0.15f))
            .padding(AvoqadoTheme.spacing.md),
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
    ) {
        Text(
            text = texto,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (boton != null) {
            OutlinedButton(onClick = onBoton) { Text(boton) }
        }
    }
}

/**
 * hz:0e9fdf20:D1: a la vista antes de «Cobrar» aunque la venta tenga muchos productos. Toma como mucho un tercio de lo que queda del
 * panel y se desliza sola: en un teléfono o una ventana chica no tapa la lista ni los botones.
 */
@Composable
private fun FranjaDeAnticipos(avisos: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .layout { contenido, limites ->
                val cabe = contenido.measure(limites.copy(maxHeight = limites.maxHeight / 3))
                layout(cabe.width, cabe.height) { cabe.place(0, 0) }
            }
            .verticalScroll(rememberScrollState()),
    ) { avisos() }
}

/** El premio de cartilla aplicado: misma forma que [DiscountItemRow], con X para quitarlo. */
@Composable
internal fun PremioDeCartillaRow(
    etiqueta: String,
    monto: String,
    onQuitar: (() -> Unit)?,
    useDenseTabletLayout: Boolean = false,
    /** «Agrega Cafés para usar el premio»: va EN LUGAR del monto (bajo la etiqueta, porque es largo y no cabe a su lado). */
    faltante: String? = null,
    /** Fase 2: «sin Limonada» bajo la etiqueta con la elección vigente. */
    sinPartes: String? = null,
    acciones: AccionesDelCombo? = null,
    /** «Usar sin Limonada», sólo si la cotización vigente lo ofrece. */
    usarSinEtiqueta: String? = null,
    /** La cotización no contestó: «Reintentar». */
    conReintentar: Boolean = false,
) {
    var confirmacion by remember { mutableStateOf<ConfirmacionSinPartes?>(null) }
    confirmacion?.let { c ->
        BarreraDeAtajos()   // pregunta abierta: F3 cerraba el carrito y se la llevaba (hz:f240839f:D8)
        AvoqadoAlertDialog(
            onDismissRequest = { confirmacion = null },
            title = { Text(c.pregunta) },
            text = { Text(c.detalle) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = { acciones?.usarSin?.invoke(c); confirmacion = null }) { Text(c.boton) }
            },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { confirmacion = null }) { Text("Cancelar") } },
        )
    }
    Column {
    val estilo = if (useDenseTabletLayout) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = AvoqadoTheme.spacing.xl,
                vertical = if (useDenseTabletLayout) AvoqadoTheme.spacing.sm else AvoqadoTheme.spacing.md,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
    ) {
        Box(
            modifier = Modifier
                .size(if (useDenseTabletLayout) 44.dp else 48.dp)
                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                .background(MaterialTheme.colorScheme.outlineVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.CardGiftcard,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(if (useDenseTabletLayout) 18.dp else 20.dp),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Premio: $etiqueta",
                style = estilo,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (faltante != null) {
                Text(text = faltante, style = MaterialTheme.typography.bodySmall, color = DiscountText)
            }
            if (sinPartes != null) {
                Text(text = sinPartes, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (faltante == null) Text(text = monto, style = estilo, color = DiscountText)
        if (onQuitar != null) {
            IconButton(onClick = onQuitar) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = "Quitar premio",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    if (acciones != null && faltante != null) {
        Column(
            modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs),
        ) {
            acciones.productosParaAgregar.forEach { producto ->
                OutlinedButton(onClick = { acciones.onAgregar(producto) }) { Text("Agregar ${producto.name}") }
            }
            if (usarSinEtiqueta != null) {
                OutlinedButton(onClick = { confirmacion = acciones.prepararUsarSin() }) { Text(usarSinEtiqueta) }
            }
            if (conReintentar) OutlinedButton(onClick = acciones.reintentar) { Text("Reintentar") }
            OutlinedButton(onClick = acciones.cobrarSinElPremio) { Text("Cobrar sin el premio") }
        }
    }
    }
}

/** Fase 2 (hz:ca384958:D3): lo que la fila del premio combo ofrece; lo arma `CheckoutScreen` con el catálogo y el menú del aparato. */
class AccionesDelCombo(
    val productosParaAgregar: List<com.avoqado.pos.pos.data.model.Product>,
    /** El MISMO toque del menú (`handleProductTap`): con modificadores abre su ficha. */
    val onAgregar: (com.avoqado.pos.pos.data.model.Product) -> Unit,
    val prepararUsarSin: () -> ConfirmacionSinPartes?,
    val usarSin: (ConfirmacionSinPartes) -> Unit,
    /** Rumbo A: el SERVIDOR cotiza ESTA venta ahora: el renglón dice «Calculando el premio…». */
    val calculando: Boolean = false,
    val reintentar: () -> Unit = {},
    /** Quita el premio del carrito; no se gasta. */
    val cobrarSinElPremio: () -> Unit = {},
)

@Composable
private fun SummaryAmountRow(
    name: String,
    amount: String,
    useDenseTabletLayout: Boolean = false,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = AvoqadoTheme.spacing.xl,
                vertical = if (useDenseTabletLayout) AvoqadoTheme.spacing.xs else AvoqadoTheme.spacing.sm,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = name,
            style = if (useDenseTabletLayout) {
                MaterialTheme.typography.bodySmall
            } else {
                MaterialTheme.typography.bodyMedium
            },
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = amount,
            style = if (useDenseTabletLayout) {
                MaterialTheme.typography.bodySmall
            } else {
                MaterialTheme.typography.bodyMedium
            },
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// MARK: - Cart Options Sheet (matching iOS: bottom sheet sliding up)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CartOptionsSheet(
    hasItems: Boolean,
    onDismiss: () -> Unit,
    onClearCart: () -> Unit,
    onAddCustomAmount: () -> Unit,
    onTarjetaDeRegalo: (() -> Unit)?,
    onUsarPuntos: (() -> Unit)? = null,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    AvoqadoModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        com.avoqado.pos.designsystem.components.ImmersiveWindow()
        Column(modifier = Modifier.fillMaxWidth()) {
            CartOptionButton(
                icon = Icons.Filled.Delete,
                title = "Vaciar carrito",
                enabled = hasItems,
                onClick = onClearCart,
            )

            HorizontalDivider(modifier = Modifier.padding(start = 56.dp))

            if (onTarjetaDeRegalo != null) {
                CartOptionButton(
                    icon = Icons.Filled.CardGiftcard,
                    title = com.avoqado.pos.giftcards.domain.TextosDeTarjetas.MOSAICO,
                    onClick = onTarjetaDeRegalo,
                )
                HorizontalDivider(modifier = Modifier.padding(start = 56.dp))
            }

            // D31 quitó «Canjear recompensa» (sólo cerraba el menú). D39 (atajo, founder 26-nov): «Usar puntos» manda la venta a
            // «Pagar después» y abre esa cuenta en Pedidos con «Recompensas»; el canje es el de la fase 1 (MenuDelCarritoEnLaEscenaTest).
            if (onUsarPuntos != null) {
                CartOptionButton(
                    icon = Icons.Filled.Loyalty,
                    title = com.avoqado.pos.pos.presentation.cart.USAR_PUNTOS,
                    enabled = hasItems,
                    onClick = onUsarPuntos,
                )
                HorizontalDivider(modifier = Modifier.padding(start = 56.dp))
            }

            CartOptionButton(
                icon = Icons.Filled.AttachMoney,
                title = "Agregar importe personalizado",
                onClick = onAddCustomAmount,
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl))
        }
    }
}

// MARK: - Cart Option Button (matching iOS: icon + title row)

@Composable
private fun CartOptionButton(
    icon: ImageVector,
    title: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = AvoqadoTheme.spacing.xl, vertical = AvoqadoTheme.spacing.lg),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = if (enabled) MaterialTheme.colorScheme.onSurface
            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
        )
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            color = if (enabled) MaterialTheme.colorScheme.onSurface
            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
        )
    }
}
