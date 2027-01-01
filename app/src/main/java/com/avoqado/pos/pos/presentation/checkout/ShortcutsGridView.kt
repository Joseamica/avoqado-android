package com.avoqado.pos.pos.presentation.checkout

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import com.avoqado.pos.core.util.formatMoney

import com.avoqado.pos.designsystem.components.CircleBackButton
import androidx.compose.material.icons.filled.CardGiftcard
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.LocalOffer
import androidx.compose.material.icons.filled.Percent
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.ConfirmationNumber
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.avoqado.pos.pos.domain.VigenciaDelDescuento
import com.avoqado.pos.pos.domain.paraOfrecer
import com.avoqado.pos.pos.domain.vigencia
import com.avoqado.pos.pos.presentation.cart.NINGUN_DESCUENTO_AHORA
import com.avoqado.pos.pos.presentation.cart.rememberAhoraDelNegocio
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.AvoqadoFullScreenModal
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.ActionGreen
import com.avoqado.pos.designsystem.theme.ActionOrange
import com.avoqado.pos.designsystem.theme.ActionPurple
import com.avoqado.pos.designsystem.theme.ActionRed
import com.avoqado.pos.designsystem.theme.ActionTeal
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.pos.data.CUPON_NO_SE_COMBINA_CON_PREMIO
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.SavedCartsRepository
import androidx.compose.ui.platform.LocalContext
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.SavedCart
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import com.avoqado.pos.pos.presentation.cart.LineaDelAutomatico
import com.avoqado.pos.pos.presentation.cart.precioSobreSuRebaja
import com.avoqado.pos.pos.presentation.cart.Restauracion
import com.avoqado.pos.pos.presentation.cart.motivoDeCuentaQueViaja
import com.avoqado.pos.designsystem.theme.Warning
import com.avoqado.pos.core.data.network.ServerErrorText

// MARK: - Shortcut Action Colors (Square-style muted tones)

private object ActionColors {
    val giftCard = ActionPurple
    val discounts = Color(0xFFE61F6B)   // Pink/Magenta
    val coupons = ActionOrange
    val payLater = ActionTeal
    val voidItems = ActionRed
    val cortesia = ActionGreen
    val createItem = Color(0xFF991A33)
    val savedCarts = ActionOrange
}

// MARK: - Shortcut Data Model

private data class ShortcutItem(
    val id: String,
    val name: String,
    val icon: ImageVector,
    val color: Color,
    val screen: ShortcutsScreen,
    val enabled: Boolean = true,
    val badge: String? = null,
)

private enum class ShortcutsScreen {
    MAIN,
    DISCOUNTS,
    COUPONS,
    VOID_ITEMS,
    CORTESIA,
    PAY_LATER,
    SAVED_CARTS,
    CREATE_ITEM,
}

// MARK: - Main Shortcuts Grid View

@Composable
fun ShortcutsGridView(
    cartViewModel: CartViewModel,
    discountsRepository: DiscountsRepository,
    onCustomerSearch: () -> Unit = {},
    reabrirPagarDespues: Boolean = false,
    onPagarDespuesReabierto: () -> Unit = {},
    selectedPayLaterCustomerName: String? = null,
    onConfirmPayLater: () -> Unit = {},
    onCreateItem: () -> Unit = {},
    onProductTap: (Product) -> Unit = {},
    canCreateProducts: Boolean = true,
    onTarjetaDeRegalo: (() -> Unit)? = null,
) {
    val cartState by cartViewModel.cartState.collectAsState()
    val allProducts by cartViewModel.enVenta.collectAsState()
    var currentScreen by remember { mutableStateOf(ShortcutsScreen.MAIN) }
    var showPayLaterModal by remember { mutableStateOf(false) }
    // 27-oct (R2-4): mientras se manda, la pantalla de «Pagar después» sigue a la vista y no se puede cerrar. Lo dice el
    // CARRITO, no esta pantalla: la venta ya salió del carrito y el envío vive en el ViewModel.
    val payLaterEnCurso by cartViewModel.pagarDespuesEnCurso.collectAsState()

    // Se pide una sola vez: esta vista se monta de nuevo cada vez que se vuelve a «Atajos» (hz:2d85d6fc:D14).
    LaunchedEffect(reabrirPagarDespues) {
        if (reabrirPagarDespues) {
            showPayLaterModal = true
            onPagarDespuesReabierto()
        }
    }

    // «Atrás» hace lo que la flecha: vuelve a los atajos (hz:94a235df:D9). Lo que se abra encima se registra después y gana.
    BackHandler(enabled = currentScreen != ShortcutsScreen.MAIN) { currentScreen = ShortcutsScreen.MAIN }

    when (currentScreen) {
        ShortcutsScreen.MAIN -> {
            ShortcutsMainGrid(
                cartState = cartState,
                allProducts = allProducts,
                onNavigate = { screen ->
                    if (screen == ShortcutsScreen.PAY_LATER) {
                        showPayLaterModal = true
                    } else {
                        currentScreen = screen
                    }
                },
                onProductTap = onProductTap,
                canCreateProducts = canCreateProducts,
                onTarjetaDeRegalo = onTarjetaDeRegalo,
            )
        }
        ShortcutsScreen.DISCOUNTS -> {
            DiscountsSubView(
                cartViewModel = cartViewModel,
                discountsRepository = discountsRepository,
                onBack = { currentScreen = ShortcutsScreen.MAIN },
            )
        }
        ShortcutsScreen.COUPONS -> {
            CouponsSubView(
                cartViewModel = cartViewModel,
                discountsRepository = discountsRepository,
                onBack = { currentScreen = ShortcutsScreen.MAIN },
            )
        }
        ShortcutsScreen.VOID_ITEMS -> {
            VoidItemsSubView(
                cartViewModel = cartViewModel,
                onBack = { currentScreen = ShortcutsScreen.MAIN },
            )
        }
        ShortcutsScreen.CORTESIA -> {
            CortesiaSubView(
                cartViewModel = cartViewModel,
                onBack = { currentScreen = ShortcutsScreen.MAIN },
            )
        }
        ShortcutsScreen.PAY_LATER -> {
            currentScreen = ShortcutsScreen.MAIN
        }
        ShortcutsScreen.SAVED_CARTS -> {
            SavedCartsSubView(
                cartViewModel = cartViewModel,
                onBack = { currentScreen = ShortcutsScreen.MAIN },
            )
        }
        ShortcutsScreen.CREATE_ITEM -> {
            CreateItemSubView(
                onBack = { currentScreen = ShortcutsScreen.MAIN },
                onCreateNew = onCreateItem,
            )
        }
    }

    // D39 (atajo): el envío de «Usar puntos» tiene su propia ventana.
    if (showPayLaterModal || (payLaterEnCurso != null && payLaterEnCurso?.deUsarPuntos != true)) {
        PayLaterFullScreenModal(
            cartState = cartState,
            selectedCustomerName = payLaterEnCurso?.cliente ?: selectedPayLaterCustomerName,
            enCurso = payLaterEnCurso,
            tarjetaSinConfirmar = remember(cartState, cartViewModel.revisionDeTarjetas.collectAsState().value) { cartViewModel.avisoDeTarjetaSinConfirmar() },
            onDismiss = {
                if (payLaterEnCurso == null) showPayLaterModal = false
            },
            onCustomerSearch = {
                showPayLaterModal = false
                onCustomerSearch()
            },
            onConfirmPayLater = {
                onConfirmPayLater()
                showPayLaterModal = false
            },
        )
    }
}

@Composable
private fun ShortcutsMainGrid(
    cartState: CartState,
    allProducts: List<Product>,
    onNavigate: (ShortcutsScreen) -> Unit,
    onProductTap: (Product) -> Unit = {},
    canCreateProducts: Boolean = true,
    onTarjetaDeRegalo: (() -> Unit)? = null,
) {
    val hasItems = !cartState.isEmpty
    val context = LocalContext.current

    // Load mosaic products from saved preferences
    val savedIds = remember { MosaicPreferences.getSavedProductIds(context) }
    val mosaicProducts = remember(savedIds, allProducts) {
        savedIds.mapNotNull { id -> allProducts.find { it.id == id } }
    }

    val shortcuts = listOfNotNull(
        if (onTarjetaDeRegalo != null) ShortcutItem(
            id = "giftcard",
            name = com.avoqado.pos.giftcards.domain.TextosDeTarjetas.MOSAICO,
            icon = Icons.Filled.CardGiftcard,
            color = ActionColors.giftCard,
            screen = ShortcutsScreen.MAIN,
        ) else null,
        if (canCreateProducts) ShortcutItem(
            id = "createitem",
            name = "Crear producto",
            icon = Icons.Filled.LocalOffer,
            color = ActionColors.createItem,
            screen = ShortcutsScreen.CREATE_ITEM,
        ) else null,
        ShortcutItem(
            id = "discounts",
            name = "Descuentos",
            icon = Icons.Filled.Percent,
            color = ActionColors.discounts,
            screen = ShortcutsScreen.DISCOUNTS,
        ),
        ShortcutItem(
            id = "coupons",
            name = "Cupones",
            icon = Icons.Outlined.ConfirmationNumber,
            color = ActionColors.coupons,
            screen = ShortcutsScreen.COUPONS,
        ),
        ShortcutItem(
            id = "voiditems",
            name = "Cancelar productos",
            icon = Icons.Filled.Delete,
            color = ActionColors.voidItems,
            screen = ShortcutsScreen.VOID_ITEMS,
            enabled = hasItems,
        ),
        ShortcutItem(
            id = "cortesia",
            name = "Cortesía",
            icon = Icons.Filled.Favorite,
            color = ActionColors.cortesia,
            screen = ShortcutsScreen.CORTESIA,
            enabled = hasItems,
        ),
        ShortcutItem(
            id = "paylater",
            name = "Pagar después",
            icon = Icons.Filled.Schedule,
            color = ActionColors.payLater,
            screen = ShortcutsScreen.PAY_LATER,
            enabled = hasItems,
        ),
        ShortcutItem(
            id = "savedcarts",
            name = "Carritos guardados",
            icon = Icons.Filled.ShoppingCart,
            color = ActionColors.savedCarts,
            screen = ShortcutsScreen.SAVED_CARTS,
        ),
    )

    Column(modifier = Modifier.fillMaxSize()) {
        // Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.md),
        ) {
            Text(
                text = "Atajos",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
        }

        // Combined grid: mosaic products + action shortcuts
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            contentPadding = PaddingValues(AvoqadoTheme.spacing.lg),
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
            modifier = Modifier.fillMaxSize(),
        ) {
            // Mosaic products section
            if (mosaicProducts.isNotEmpty()) {
                item(span = { GridItemSpan(2) }) {
                    Text(
                        text = "Favoritos",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.xs),
                    )
                }

                items(mosaicProducts, key = { "mosaic_${it.id}" }) { product ->
                    MosaicProductTile(
                        product = product,
                        onClick = { onProductTap(product) },
                    )
                }

                item(span = { GridItemSpan(2) }) {
                    Text(
                        text = "Acciones",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(
                            top = AvoqadoTheme.spacing.md,
                            bottom = AvoqadoTheme.spacing.xs,
                        ),
                    )
                }
            }

            // Action shortcuts
            items(shortcuts, key = { it.id }) { shortcut ->
                ShortcutTile(
                    shortcut = shortcut,
                    onClick = {
                        if (shortcut.enabled) {
                            if (shortcut.id == "giftcard") onTarjetaDeRegalo?.invoke()
                            else onNavigate(shortcut.screen)
                        }
                    },
                )
            }
        }
    }
}

// MARK: - Shortcut Tile (matching iOS: colored bg, icon top-left, name bottom-left, badge top-right)

@Composable
private fun ShortcutTile(
    shortcut: ShortcutItem,
    onClick: () -> Unit,
) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val tileWidth = maxWidth
        // Responsive height: ~40% of tile width, clamped so very narrow/very wide
        // split-view columns still look proportional (small iPad ≈88dp, large ≈124dp).
        val tileHeight = (tileWidth.value * 0.4f).dp.coerceIn(80.dp, 130.dp)
        val isCompact = tileHeight < 100.dp
        val innerPad = if (isCompact) 10.dp else 14.dp
        val iconSize = if (isCompact) 18.dp else 22.dp

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(tileHeight)
                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
                // Apagado = gris neutro. Antes era el color con un velo de fondo al 55 %: en modo claro quedaba
                // pastel y la letra casi no se leía (revisión visual, 30-oct). Espejo de iOS `ShortcutTile`.
                .background(if (shortcut.enabled) shortcut.color else MaterialTheme.colorScheme.surfaceVariant)
                .clickable(enabled = shortcut.enabled, onClick = onClick),
        ) {
            // Icon at top-left
            Icon(
                imageVector = shortcut.icon,
                contentDescription = null,
                tint = if (shortcut.enabled) Color.White.copy(alpha = 0.7f) else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    // El margen va ANTES del tamaño: al revés, el padding se comía el ícono (22 − 14 = 8 dp).
                    .align(Alignment.TopStart)
                    .padding(start = innerPad, top = innerPad)
                    .size(iconSize),
            )

            // Name at bottom-left
            Text(
                text = shortcut.name,
                style = if (isCompact) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = if (shortcut.enabled) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = innerPad, bottom = innerPad, end = innerPad),
            )

            // Badge at top-right
            shortcut.badge?.let { badge ->
                Text(
                    text = badge,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (shortcut.enabled) Color.White.copy(alpha = 0.9f) else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(innerPad - 4.dp)
                        .background(
                            if (shortcut.enabled) Color.White.copy(alpha = 0.2f) else MaterialTheme.colorScheme.outlineVariant,
                            RoundedCornerShape(AvoqadoTheme.cornerRadius.sm),
                        )
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
        }
    }
}

// MARK: - Mosaic Product Tile (quick-add product button)

@Composable
private fun MosaicProductTile(
    product: Product,
    onClick: () -> Unit,
) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val tileWidth = maxWidth
        val tileHeight = (tileWidth.value * 0.4f).dp.coerceIn(80.dp, 130.dp)
        val isCompact = tileHeight < 100.dp
        val innerPad = if (isCompact) 10.dp else 14.dp
        val chipSize = if (isCompact) 22.dp else 28.dp

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(tileHeight)
                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .clickable(onClick = onClick),
        ) {
            // Initials at top-left
            Box(
                modifier = Modifier
                    .padding(start = innerPad, top = innerPad)
                    .size(chipSize)
                    .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.sm))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f))
                    .align(Alignment.TopStart),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = product.name.take(2).uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            // Price at top-right
            Text(
                text = product.displayPrice,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = innerPad, end = innerPad),
            )

            // Name at bottom-left
            Text(
                text = product.name,
                style = if (isCompact) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = innerPad, bottom = innerPad, end = innerPad),
            )
        }
    }
}

// MARK: - Breadcrumb Header (matching iOS: back button + Shortcuts > Title)

@Composable
private fun BreadcrumbHeader(
    title: String,
    onBack: () -> Unit,
) {
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
        ) {
            // Back button
            CircleBackButton(onClick = onBack)

            // Breadcrumb: Shortcuts > Title
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
            ) {
                Text(
                    text = "Atajos",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Icon(
                    Icons.Outlined.ChevronRight,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        HorizontalDivider()
    }
}

// MARK: - Discounts Sub View

@Composable
private fun DiscountsSubView(
    cartViewModel: CartViewModel,
    discountsRepository: DiscountsRepository,
    onBack: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        BreadcrumbHeader(title = "Descuentos", onBack = onBack)
        OrderDiscountsContent(cartViewModel = cartViewModel, discountsRepository = discountsRepository)
    }
}

/**
 * Descuentos de la CUENTA COMPLETA: aplicar, quitar y el manual.
 *
 * 🔴 Vive UNA sola vez y tiene DOS entradas (founder, 2026-09-01): el atajo
 * "Descuentos" de Shortcuts y el "Agregar descuento" del carrito. Duplicar la
 * lista sería la trampa de siempre — dos copias que se separan y una acaba sin
 * el descuento manual o sin el botón de quitar.
 */
@Composable
internal fun OrderDiscountsContent(
    cartViewModel: CartViewModel,
    discountsRepository: DiscountsRepository,
    modifier: Modifier = Modifier,
) {
    val discounts by discountsRepository.discounts.collectAsState()
    val cartState by cartViewModel.cartState.collectAsState()
    // hz:3f9045b4:D2: la lista se vuelve a pedir al abrir, para que un cupón puesto en el panel en pleno turno ya no salga aquí
    // (lo que ya está en el carrito se queda, como Square). Sin red sigue la guardada.
    LaunchedEffect(Unit) { discountsRepository.fetchDiscounts(enFondo = true) }
    var ahora by rememberAhoraDelNegocio(cartViewModel::ahoraDelNegocio)
    // hz:3f9045b4:D2: los de cupón no se ofrecen; se dan con su código.
    val deCuenta = discounts.filter { it.seOfreceEnCaja && it.discountScope == com.avoqado.pos.pos.data.model.DiscountScope.ORDER }
    val orderDiscounts = remember(deCuenta) { deCuenta.paraOfrecer(ahora, setOfNotNull(cartState.orderDiscount?.id)) }
    var showManualDiscount by remember { mutableStateOf(false) }
    // f998c8: con «Pedir motivo», el descuento elegido espera su motivo antes de ponerse (como Toast).
    var esperandoMotivo by remember { mutableStateOf<Discount?>(null) }
    // hz:427d8cf9:D1: con una parte ya cobrada no se pone ni se quita ninguno; se dice desde que se abre la hoja.
    val parteCobrada = cartViewModel.precioYaDecidido()
    fun aplicar(discount: Discount) {
        ahora = cartViewModel.ahoraDelNegocio()
        if (discount.vigencia(ahora) != VigenciaDelDescuento.Disponible) return // su hora terminó con la hoja abierta: la fila ya lo dice
        if (cartViewModel.motivosDeDescuento.sePide && !parteCobrada) esperandoMotivo = discount else cartViewModel.applyOrderDiscount(discount)
    }

    Column(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(AvoqadoTheme.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
        ) {
            // Applied discount info
            cartState.orderDiscount?.let { discount ->
                // D19 (Codex r1 #6): dormido (no llega a su mínimo) no se pinta como «aplicado» ni en verde.
                val dormido = cartState.descuentoDeCuentaDormido
                val tono = if (dormido) Warning else Success
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(tono.copy(alpha = 0.1f), RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
                        .padding(AvoqadoTheme.spacing.lg),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                ) {
                    Icon(
                        if (dormido) Icons.Filled.Schedule else Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = tono,
                        modifier = Modifier.size(20.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (dormido) "${discount.name} · todavía no aplica" else "${discount.name} aplicado",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        // D19: puesto pero sin llegar a su mínimo: no rebaja todavía y vuelve solo al llegar.
                        cartState.faltaParaElMinimoDeCuentaCents.takeIf { it > 0 }?.let { falta ->
                            Text(
                                text = com.avoqado.pos.pos.data.model.textoDeCompraMinima(discount, falta),
                                style = MaterialTheme.typography.bodySmall,
                                color = Warning,
                            )
                        }
                        // f998c8: el motivo que se eligió, a la vista.
                        cartState.motivoDeCuentaQueViaja?.let { motivo ->
                            Text(
                                text = "Motivo: $motivo",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Text(
                        text = "-${discount.displayValue}",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = tono,
                    )
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .clickable { cartViewModel.applyOrderDiscount(null) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Filled.Close,
                            contentDescription = "Quitar descuento",
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // D6: quien no tiene «Aplicar descuentos» y no puede pedir el PIN (sin red, o PIN apagado): se dice aquí mismo.
            val avisoDeDescuento by cartViewModel.avisoDeDescuento.collectAsState()
            val avisoFijo = if (parteCobrada) com.avoqado.pos.pos.presentation.cart.PRECIO_CON_PARTE_COBRADA else avisoDeDescuento?.takeIf {
                it == com.avoqado.pos.pos.presentation.cart.DESCUENTO_DE_CUENTA_SIN_RED ||
                    it == com.avoqado.pos.pos.presentation.cart.DESCUENTO_DE_CUENTA_SIN_PERMISO
            }
            avisoFijo?.let { aviso ->
                Text(
                    text = aviso,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Warning,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Warning.copy(alpha = 0.1f), RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
                        .padding(AvoqadoTheme.spacing.lg),
                )
            }

            // Manual discount button
            OutlinedButton(
                onClick = { showManualDiscount = !showManualDiscount },
                enabled = !parteCobrada,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
            ) {
                Text("Descuento manual")
            }

            // Manual discount entry
            if (showManualDiscount) {
                ManualDiscountEntry(
                    onApply = { name, value, isPercentage ->
                        val discount = Discount(
                            id = "manual_${System.currentTimeMillis()}",
                            name = name.ifBlank { "Descuento manual" },
                            value = value,
                            type = if (isPercentage) "PERCENTAGE" else "FIXED",
                            scope = "ORDER",
                        )
                        aplicar(discount)
                        showManualDiscount = false
                    },
                )
            }

            // Predefined discounts
            if (orderDiscounts.isNotEmpty()) {
                Text(
                    text = "Descuentos predefinidos",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = AvoqadoTheme.spacing.sm),
                )

                orderDiscounts.forEach { discount ->
                    // D19 (Codex r7 #4): el aplicado se pinta con el descuento de la VENTA, el mismo que el encabezado y el cobro (D13: un
                    // mínimo nuevo del panel no toca la venta abierta); con el del catálogo decía «aplicado» y «faltan $150» a la vez.
                    val puesto = cartState.orderDiscount?.takeIf { it.id == discount.id }
                    DiscountCard(
                        discount = puesto ?: discount,
                        isApplied = puesto != null,
                        faltaParaElMinimoCents = if (puesto != null) cartState.faltaParaElMinimoDeCuentaCents else cartState.faltaParaElMinimoCents(discount),
                        fueraDeHora = if (puesto != null) null else discount.vigencia(ahora).razon,
                        onClick = {
                            if (puesto != null) {
                                cartViewModel.applyOrderDiscount(null)
                            } else {
                                aplicar(discount)
                            }
                        },
                    )
                }
            }

            if (orderDiscounts.isEmpty() && !showManualDiscount) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = AvoqadoTheme.spacing.xxxl),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (deCuenta.isEmpty()) "No hay descuentos predefinidos" else NINGUN_DESCUENTO_AHORA,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
    esperandoMotivo?.let { pendiente ->
        com.avoqado.pos.pos.presentation.components.DialogoMotivoDeDescuento(
            motivos = cartViewModel.motivosDeDescuento.lista,
            titulo = "Motivo del descuento",
            detalle = listOf(pendiente.name),
            textoConfirmar = "Aplicar descuento",
            onConfirmar = { motivo ->
                cartViewModel.applyOrderDiscount(pendiente, motivo)
                esperandoMotivo = null
            },
            onCancelar = { esperandoMotivo = null },
        )
    }
}

/** Codex D21 r7: el tope del monto fijo es lo que el SERVIDOR guarda (`OrderDiscount.value`, Decimal(10,4)): $999,999.99. */
private const val MAX_DESCUENTO_FIJO_CENTS = 99_999_999L

/**
 * Codex D21 r8 #1: sólo un decimal normal (dígitos y un punto), sin espacios alrededor; `1.25E+1`, signo o coma no son un número aquí.
 * r9 #1: un dígito de otro alfabeto (`１５` de ancho completo) se lee antes como 0-9: en WINDOWS (JVM) `\d` sólo es 0-9 y en ANDROID
 * cualquier dígito, así que la regla va con 0-9 explícito y las dos apps leen lo mismo.
 */
private val NUMERO_NORMAL = Regex("""[0-9]+\.?[0-9]*|\.[0-9]+""")

private fun numeroDelDescuentoManual(texto: String): java.math.BigDecimal? =
    texto.trim().map { c -> c.digitToIntOrNull()?.let { '0' + it } ?: c }.joinToString("")
        .takeIf { NUMERO_NORMAL.matches(it) }?.toBigDecimalOrNull()

/**
 * Codex D21 r4 #2: lo que el formulario «Descuento manual» (Cobrar y Mesas) no puede aplicar se dice ahí, antes de pedir el PIN: más de
 * 100 % (Mesas lo rechaza y la llave del PIN del gerente no lo admite) o un monto que el SERVIDOR no guarda. Vacío, letras o cero: null
 * (el botón no aplica, como antes).
 */
internal fun errorDelDescuentoManual(texto: String, esPorcentaje: Boolean): String? {
    val valor = numeroDelDescuentoManual(texto) ?: return null
    return when {
        valor.signum() <= 0 -> null
        esPorcentaje && valor > java.math.BigDecimal(100) -> "El porcentaje no puede ser mayor a 100"
        !esPorcentaje && valor.movePointRight(2) > java.math.BigDecimal(MAX_DESCUENTO_FIJO_CENTS) ->
            "El monto no puede ser mayor a " + formatMoney(MAX_DESCUENTO_FIJO_CENTS / 100.0)
        else -> null
    }
}

/**
 * Codex D21 r5 #4: lo que «Aplicar descuento» aplica se lee IGUAL que lo que se revisa (sin espacios, sólo un número decimal normal:
 * `toDoubleOrNull` aceptaba « 1000 », «Infinity» o «10f» que la revisión no veía). null = no aplica.
 */
internal fun valorDelDescuentoManual(texto: String, esPorcentaje: Boolean): Double? {
    val valor = numeroDelDescuentoManual(texto) ?: return null
    return if (valor.signum() > 0 && errorDelDescuentoManual(texto, esPorcentaje) == null) valor.toDouble() else null
}

/** El formulario del descuento manual (nombre, % o $, valor). Lo reusan MOSTRADOR (aquí) y MESAS (`TableOrderScreen`, 7133e3). */
@Composable
internal fun ManualDiscountEntry(
    onApply: (name: String, value: Double, isPercentage: Boolean) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var value by remember { mutableStateOf("") }
    var isPercentage by remember { mutableStateOf(true) }
    val error = errorDelDescuentoManual(value, isPercentage)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
            .padding(AvoqadoTheme.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
    ) {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Nombre (opcional)") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        Row(
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
        ) {
            // Percentage toggle
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                    .background(
                        if (isPercentage) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceVariant,
                    )
                    .clickable { isPercentage = true }
                    .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.md),
            ) {
                Text(
                    text = "%",
                    color = if (isPercentage) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            // Fixed toggle
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                    .background(
                        if (!isPercentage) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceVariant,
                    )
                    .clickable { isPercentage = false }
                    .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.md),
            ) {
                Text(
                    text = "$",
                    color = if (!isPercentage) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        OutlinedTextField(
            value = value,
            onValueChange = { value = it },
            label = { Text(if (isPercentage) "Porcentaje" else "Monto") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            isError = error != null,
            supportingText = error?.let { { Text(it) } },
        )

        PrimaryButton(
            text = "Aplicar descuento",
            onClick = {
                val numValue = valorDelDescuentoManual(value, isPercentage) ?: return@PrimaryButton
                onApply(name, numValue, isPercentage)
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun DiscountCard(
    discount: Discount,
    isApplied: Boolean,
    onClick: () -> Unit,
    /** D19: con la venta de ahora no llega a su «Compra mínima»: en gris y sin tocar (puesto, sí se puede quitar). */
    faltaParaElMinimoCents: Long = 0L,
    /** hz:2eb4740a:D2: por qué no toca ahora; gana a la compra mínima. */
    fueraDeHora: String? = null,
) {
    // Fuera de su hora sale en gris y el SERVIDOR no lo rechaza (28-dic): docs/decisiones-de-producto/precedentes.md
    val gris = Modifier.alpha(if (fueraDeHora != null) 0.5f else 1f) // la razón no: se tiene que leer
    val noLlega = faltaParaElMinimoCents > 0 && !isApplied && fueraDeHora == null
    // Puesto pero dormido: el marco dice «es el elegido» en ámbar, no en verde de «aplicado».
    val tono = if (faltaParaElMinimoCents > 0) Warning else Success
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (noLlega) 0.5f else 1f)
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
            .background(
                if (isApplied) tono.copy(alpha = 0.08f)
                else MaterialTheme.colorScheme.surfaceVariant,
            )
            .border(
                width = if (isApplied) 1.dp else 0.dp,
                color = if (isApplied) tono else Color.Transparent,
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
            )
            .clickable(enabled = !noLlega && fueraDeHora == null, onClick = onClick)
            .padding(AvoqadoTheme.spacing.lg),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = discount.name,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                modifier = gris,
            )
            Text(
                text = fueraDeHora ?: if (faltaParaElMinimoCents > 0) {
                    com.avoqado.pos.pos.data.model.textoDeCompraMinima(discount, faltaParaElMinimoCents)
                } else {
                    when (discount.discountScope) {
                        com.avoqado.pos.pos.data.model.DiscountScope.ORDER -> "Aplica a toda la orden"
                        com.avoqado.pos.pos.data.model.DiscountScope.ITEM -> "Aplica a productos especificos"
                        com.avoqado.pos.pos.data.model.DiscountScope.CATEGORY -> "Aplica a categorías"
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (faltaParaElMinimoCents > 0 && fueraDeHora == null) Warning else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = discount.displayValue,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = if (isApplied) tono else MaterialTheme.colorScheme.onSurface,
            modifier = gris,
        )
    }
}

// MARK: - Coupons Sub View (with API validation, matching iOS)

@Composable
private fun CouponsSubView(
    cartViewModel: CartViewModel,
    discountsRepository: DiscountsRepository,
    onBack: () -> Unit,
) {
    var couponCode by remember { mutableStateOf("") }
    var isValidating by remember { mutableStateOf(false) }
    var validatedCoupon by remember { mutableStateOf<com.avoqado.pos.pos.data.model.CouponCode?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val coroutineScope = rememberCoroutineScope()
    val cartState by cartViewModel.cartState.collectAsState()
    val cliente by cartViewModel.selectedCustomer.collectAsState()

    Column(modifier = Modifier.fillMaxSize()) {
        BreadcrumbHeader(title = "Cupones", onBack = onBack)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(AvoqadoTheme.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg),
        ) {
            Text(
                text = "Ingresa el código del cupón",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )

            OutlinedTextField(
                value = couponCode,
                onValueChange = {
                    // hz:9520ac8a:D2: sin `uppercase()` aquí (se comía letras con el autocompletado; visto en la D3). El código viaja en
                    // mayúsculas desde `validateCoupon`, y el teclado ya escribe en mayúsculas.
                    couponCode = it
                    validatedCoupon = null
                    errorMessage = null
                },
                label = { Text("Código de cupón") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.Characters,
                    autoCorrectEnabled = false,
                ),
            )

            PrimaryButton(
                text = if (isValidating) "Validando..." else "Validar cupón",
                onClick = {
                    coroutineScope.launch {
                        isValidating = true
                        errorMessage = null
                        validatedCoupon = null
                        when (val result = discountsRepository.validateCoupon(couponCode, cartState.baseDelCuponCents, cliente?.id)) {
                            is DiscountsRepository.CouponResult.Valid -> {
                                // El SERVIDOR los rechaza juntos al crear la venta (Codex D5 r1 #3); se dice aquí, antes de aplicarlo.
                                if (cartState.pendingStampReward != null) {
                                    errorMessage = CUPON_NO_SE_COMBINA_CON_PREMIO
                                } else {
                                    validatedCoupon = result.coupon
                                }
                            }
                            is DiscountsRepository.CouponResult.Invalid -> {
                                errorMessage = result.reason
                            }
                            DiscountsRepository.CouponResult.SinConexion -> {
                                errorMessage = com.avoqado.pos.pos.data.CUPON_SIN_RED_AL_VALIDAR
                            }
                            is DiscountsRepository.CouponResult.Error -> {
                                errorMessage = ServerErrorText.humanize(result.message)
                            }
                        }
                        isValidating = false
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = couponCode.isNotBlank() && !isValidating,
            )

            // Error message
            errorMessage?.let { error ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(ActionRed.copy(alpha = 0.1f), RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
                        .padding(AvoqadoTheme.spacing.lg),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                ) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = null,
                        tint = ActionRed,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodyMedium,
                        color = ActionRed,
                    )
                }
            }

            // Validated coupon card
            validatedCoupon?.let { coupon ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Success.copy(alpha = 0.1f), RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
                        .border(1.dp, Success, RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
                        .padding(AvoqadoTheme.spacing.lg),
                    verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                    ) {
                        Icon(
                            Icons.Filled.CheckCircle,
                            contentDescription = null,
                            tint = Success,
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            text = coupon.name,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = coupon.displayValue,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = Success,
                        )
                    }

                    coupon.estimatedSavings?.let { savings ->
                        Text(
                            text = "Ahorro estimado: ${formatMoney(savings)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = Success,
                        )
                    }

                    PrimaryButton(
                        text = "Aplicar cupón",
                        onClick = {
                            cartViewModel.applyOrderDiscount(coupon.toDiscount())
                            onBack()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

// MARK: - Void Items Sub View

@Composable
private fun VoidItemsSubView(
    cartViewModel: CartViewModel,
    onBack: () -> Unit,
) {
    val cartState by cartViewModel.cartState.collectAsState()
    var selectedItemIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var voidReason by remember { mutableStateOf("") }
    var valeAQuitar by remember { mutableStateOf<com.avoqado.pos.pos.presentation.cart.RenglonDeVale?>(null) }
    val anular = {
        cartViewModel.quitarMarcados(selectedItemIds)
        onBack()
    }

    valeAQuitar?.let { vale ->
        com.avoqado.pos.designsystem.components.AvoqadoDialog(
            title = "Quitar el vale completo",
            description = com.avoqado.pos.pos.presentation.cart.avisoDeValeCompleto(vale),
            onDismiss = { valeAQuitar = null },
            actionButton = {
                PrimaryButton(
                    text = "Quitar vale",
                    destructive = true,
                    fullWidth = true,
                    onClick = {
                        valeAQuitar = null
                        anular()
                    },
                )
            },
            content = {},
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        BreadcrumbHeader(title = "Cancelar productos", onBack = onBack)

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(AvoqadoTheme.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
        ) {
            Text(
                text = "Selecciona los productos a cancelar",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )

            cartState.items.forEach { item ->
                val isSelected = selectedItemIds.contains(item.id)
                VoidItemRow(
                    item = item,
                    isSelected = isSelected,
                    onClick = {
                        selectedItemIds = if (isSelected) {
                            selectedItemIds - item.id
                        } else {
                            selectedItemIds + item.id
                        }
                    },
                )
            }

            if (selectedItemIds.isNotEmpty()) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))

                OutlinedTextField(
                    value = voidReason,
                    onValueChange = { voidReason = it },
                    label = { Text("Motivo de la cancelación (obligatorio)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            }
        }

        if (selectedItemIds.isNotEmpty()) {
            HorizontalDivider()
            Box(modifier = Modifier.padding(AvoqadoTheme.spacing.lg)) {
                PrimaryButton(
                    text = "Cancelar ${selectedItemIds.size} producto${if (selectedItemIds.size == 1) "" else "s"}",
                    onClick = {
                        if (voidReason.isNotBlank()) {
                            // Sólo con un SERVIDOR de antes: se lleva el vale completo, y si quedan productos suyos sin marcar se avisa.
                            valeAQuitar = com.avoqado.pos.pos.presentation.cart.valeQueSeVaCompleto(cartState.items, selectedItemIds)
                            if (valeAQuitar == null) anular()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = voidReason.isNotBlank(),
                )
            }
        }
    }
}

@Composable
internal fun VoidItemRow(
    item: CartItem,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
            .background(
                if (isSelected) ActionRed.copy(alpha = 0.1f)
                else MaterialTheme.colorScheme.surfaceVariant,
            )
            .border(
                width = if (isSelected) 1.dp else 0.dp,
                color = if (isSelected) ActionRed else Color.Transparent,
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
            )
            .clickable(onClick = onClick)
            .padding(AvoqadoTheme.spacing.lg),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.name,
                style = MaterialTheme.typography.titleSmall,
            )
            if (item.quantity > 1) {
                Text(
                    text = "x${item.quantity}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            item.modifiersSummaryEnCaja?.let {
                Text(text = it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            // En gris: el verde no se lee bien sobre estos fondos (4.46:1).
            LineaDelAutomatico(item, colorDelImporte = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(
            text = formatMoney(item.precioSobreSuRebaja / 100.0),
            style = MaterialTheme.typography.bodyMedium,
            color = if (isSelected) ActionRed else MaterialTheme.colorScheme.onSurface,
        )
    }
}

// MARK: - Cortesia Sub View (whole-order 100% discount, matching iOS)

@Composable
internal fun CortesiaSubView(
    cartViewModel: CartViewModel,
    onBack: () -> Unit,
) {
    val cartState by cartViewModel.cartState.collectAsState()
    var cortesiaReason by remember { mutableStateOf("") }
    var showConfirmation by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize()) {
        BreadcrumbHeader(title = "Cortesía", onBack = onBack)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(AvoqadoTheme.spacing.lg),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg),
        ) {
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl))

            // Big heart icon
            Icon(
                Icons.Filled.Favorite,
                contentDescription = null,
                modifier = Modifier.size(60.dp),
                tint = ActionGreen,
            )

            Text(
                text = "Aplicar cortesía",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )

            Text(
                text = "Se aplicará un descuento del 100% a la cuenta actual",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // Current subtotal card
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        MaterialTheme.colorScheme.surfaceVariant,
                        RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
                    )
                    .padding(AvoqadoTheme.spacing.lg),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Subtotal actual",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = cartState.subtotalDisplay,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
            }

            // Reason field (optional)
            OutlinedTextField(
                value = cortesiaReason,
                onValueChange = { cortesiaReason = it },
                label = { Text("Razón de cortesía (opcional)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))

            // Apply button (green)
            PrimaryButton(
                text = "Aplicar cortesía",
                onClick = { showConfirmation = true },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    // Confirmation dialog
    if (showConfirmation) {
        val discount = remember {
            Discount(
                id = "${com.avoqado.pos.pos.presentation.cart.CORTESIA_DE_CUENTA_PREFIJO}${System.currentTimeMillis()}",
                name = "Cortesía",
                value = 100.0,
                type = "PERCENTAGE",
                scope = "ORDER",
            )
        }
        // Lo que baja de verdad: el subtotal todavía trae lo que ya rebajaron los productos (hz:2eb4740a:D14).
        val rebajaCents = cartState.copy(orderDiscount = discount, descuentoDeCuentaCongelado = null).orderDiscountCents
        AvoqadoDialog(
            title = "Confirmar cortesía",
            description = "Se aplicará un descuento del 100% (${com.avoqado.pos.core.util.formatMoneyFromCents(rebajaCents)}) a la cuenta.",
            onDismiss = { showConfirmation = false },
            actionButton = {
                PrimaryButton(
                    text = "Confirmar",
                    onClick = {
                        showConfirmation = false
                        // f998c8 (Codex r2 #2): la cortesía trae su propia razón y no pide otra de la lista. Antes la razón escrita
                        // se tiraba; ahora viaja como su motivo (y sale en Reportes → Descuentos).
                        val escrita = cortesiaReason.trim().takeIf { it.isNotEmpty() }
                        cartViewModel.applyOrderDiscount(discount, escrita?.let { com.avoqado.pos.pos.domain.MotivoElegido.de(it.take(60), null) })
                        onBack()
                    },
                    fullWidth = true,
                )
            },
        ) {
            Text(
                text = "Si no era tu intención, cierra con la X.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// MARK: - Pay Later Fullscreen Modal

@Composable
private fun PayLaterFullScreenModal(
    cartState: CartState,
    onDismiss: () -> Unit,
    onCustomerSearch: () -> Unit,
    selectedCustomerName: String?,
    onConfirmPayLater: () -> Unit,
    enCurso: com.avoqado.pos.pos.presentation.cart.EnvioPagarDespues?,
    /** hz:15ec4b14:D11: aquí es donde todavía se puede ir a ver la terminal; quien cobre la cuenta después ya no sabrá de esa tarjeta. */
    tarjetaSinConfirmar: String?,
) {
    // Mientras se manda, Atrás y la X llegan a `onDismiss`, que no cierra (R2-4).
    val isConfirmingPayLater = enCurso != null
    AvoqadoFullScreenModal(
        title = "Pagar después",
        onDismiss = onDismiss,
        primaryActionText = if (selectedCustomerName.isNullOrBlank()) null else {
            if (isConfirmingPayLater) com.avoqado.pos.pos.presentation.cart.GUARDANDO_LA_CUENTA else "Continuar"
        },
        onPrimaryAction = if (selectedCustomerName.isNullOrBlank()) null else onConfirmPayLater,
        primaryActionEnabled = !isConfirmingPayLater,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = AvoqadoTheme.spacing.lg),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                Icons.Filled.Schedule,
                contentDescription = null,
                modifier = Modifier.size(60.dp),
                tint = ActionTeal,
            )
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
            Text(
                text = "Pagar después",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
            Text(
                text = "Vincula esta cuenta a un cliente para que pueda pagarla más tarde",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.xl),
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

            // Deferred total card
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        MaterialTheme.colorScheme.surfaceVariant,
                        RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
                    )
                    .padding(AvoqadoTheme.spacing.lg),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Total a diferir",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    // La venta ya salió del carrito mientras se manda: su total es el de la operación.
                    // Fase 2 (r5 #5): sin el premio combo, que se usa al cobrar.
                    text = enCurso?.let { com.avoqado.pos.core.util.formatMoneyFromCents(it.totalCents) } ?: cartState.sinCombo().totalDisplay,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
            }
            if (enCurso == null) listOfNotNull(
                tarjetaSinConfirmar,
                com.avoqado.pos.pos.presentation.cart.PREMIO_COMBO_SOLO_AL_COBRAR.takeIf { cartState.premioEsCombo },
            ).forEach { aviso ->
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                Text(
                    text = aviso,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xl))

            if (selectedCustomerName.isNullOrBlank()) {
                PrimaryButton(
                    text = "Seleccionar cliente",
                    onClick = onCustomerSearch,
                )
            } else {
                Text(
                    text = "Cliente seleccionado",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xs))
                Text(
                    text = selectedCustomerName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
                OutlinedButton(
                    onClick = onCustomerSearch,
                    enabled = !isConfirmingPayLater,
                    shape = RoundedCornerShape(50),
                ) {
                    Text("Cambiar cliente")
                }
            }
        }
    }
}

// MARK: - Create Item Sub View (matching iOS: choose option sheet)

@Composable
private fun CreateItemSubView(
    onBack: () -> Unit,
    onCreateNew: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        BreadcrumbHeader(title = "Crear producto", onBack = onBack)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(AvoqadoTheme.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            Text(
                text = "Elegir opción",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.lg),
            )

            // Option 1: Create new item
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onCreateNew)
                    .padding(vertical = AvoqadoTheme.spacing.lg),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
            ) {
                Icon(
                    Icons.Filled.Add,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "Crear producto nuevo",
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    Icons.Outlined.ChevronRight,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            HorizontalDivider()

            // Option 2: Add variant (Coming soon)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = AvoqadoTheme.spacing.lg),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
            ) {
                Icon(
                    Icons.Filled.Search,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Agregar variante a un producto existente",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Próximamente",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    )
                }
                Icon(
                    Icons.Outlined.ChevronRight,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                )
            }
        }
    }
}

// MARK: - Saved Carts Sub View

@Composable
private fun SavedCartsSubView(
    cartViewModel: CartViewModel,
    onBack: () -> Unit,
) {
    val savedCarts by cartViewModel.savedCarts.collectAsState()
    val revision by cartViewModel.revisionDeTarjetas.collectAsState()
    LaunchedEffect(Unit) { cartViewModel.revisarCarritosEnDuda() }
    var confirmarRestauracion by remember { mutableStateOf<SavedCart?>(null) }
    // Por qué no se puede restaurar (vales con abono, o una copia ya dejada para pagar después); null = nada que decir.
    var restauracionBloqueada by remember { mutableStateOf<String?>(null) }
    // D13: borrar pide confirmación. Un toque por error perdía una venta guardada sin cobrar; iOS pide «Editar» y seleccionar.
    var confirmarEliminacion by remember { mutableStateOf<SavedCart?>(null) }

    Column(modifier = Modifier.fillMaxSize()) {
        BreadcrumbHeader(title = "Carritos guardados", onBack = onBack)

        if (savedCarts.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(AvoqadoTheme.spacing.lg),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    Icons.Filled.ShoppingCart,
                    contentDescription = null,
                    modifier = Modifier.size(48.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                )
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
                Text(
                    text = "No hay carritos guardados",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(AvoqadoTheme.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
            ) {
                savedCarts.forEach { cart ->
                    SavedCartCard(
                        cart = cart,
                        cobradoConTarjetaEn = remember(cart, revision) { cartViewModel.yaCobradoConTarjeta(cart) },
                        onRestore = {
                            when (val r = cartViewModel.restoreSavedCart(cart)) {
                                Restauracion.Hecha -> onBack()
                                is Restauracion.PideConfirmacion -> confirmarRestauracion = cart
                                is Restauracion.BloqueadaPorAbono -> restauracionBloqueada = r.motivo
                                Restauracion.YaDejadaParaDespues ->
                                    restauracionBloqueada = com.avoqado.pos.pos.presentation.cart.YA_SE_DEJO_PARA_PAGAR_DESPUES
                                is Restauracion.YaCobrado ->
                                    restauracionBloqueada = com.avoqado.pos.pos.presentation.cart.textoYaCobrado(r.en)
                                // D9: el cobro se abrió; el carrito ya avisó encima del cobro.
                                Restauracion.CobroAbierto -> Unit
                            }
                        },
                        onDelete = { confirmarEliminacion = cart },
                    )
                }
            }
        }
    }

    confirmarEliminacion?.let { carrito ->
        AvoqadoDialog(
            title = "¿Eliminar «${carrito.name}»?",
            description = "Se borra esta venta guardada y no se puede recuperar.",
            onDismiss = { confirmarEliminacion = null },
            actionButton = {
                PrimaryButton(text = "Eliminar", fullWidth = true, destructive = true, onClick = {
                    cartViewModel.deleteSavedCart(carrito.id)
                    confirmarEliminacion = null
                })
            },
        ) {
            OutlinedButton(onClick = { confirmarEliminacion = null }, shape = RoundedCornerShape(50), modifier = Modifier.fillMaxWidth()) {
                Text("Cancelar")
            }
        }
    }

    restauracionBloqueada?.let { motivo ->
        AvoqadoDialog(
            title = "No se puede restaurar",
            description = motivo,
            onDismiss = { restauracionBloqueada = null },
            actionButton = {
                PrimaryButton(text = "Entendido", fullWidth = true, onClick = { restauracionBloqueada = null })
            },
        ) {}
    }

    confirmarRestauracion?.let { copia ->
        val hora = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(copia.cobroIniciadoEn!!))
        AvoqadoDialog(
            title = "¿Restaurar este carrito?",
            description = "Este carrito ya se mandó a cobrar o a emitir como vale a las $hora. Revisa que no se haya cobrado ni emitido su vale.",
            onDismiss = { confirmarRestauracion = null },
            actionButton = {
                PrimaryButton(text = "Restaurar de todos modos", fullWidth = true, onClick = {
                    when (val r = cartViewModel.restoreSavedCart(copia, confirmado = true)) {
                        Restauracion.Hecha -> { confirmarRestauracion = null; onBack() }
                        // Ni confirmando: la copia es de una cuenta de «Pagar después» viva.
                        Restauracion.YaDejadaParaDespues -> {
                            confirmarRestauracion = null
                            restauracionBloqueada = com.avoqado.pos.pos.presentation.cart.YA_SE_DEJO_PARA_PAGAR_DESPUES
                        }
                        // La tarjeta se aprobó con este aviso abierto.
                        is Restauracion.YaCobrado -> {
                            confirmarRestauracion = null
                            restauracionBloqueada = com.avoqado.pos.pos.presentation.cart.textoYaCobrado(r.en)
                        }
                        Restauracion.CobroAbierto -> confirmarRestauracion = null
                        else -> Unit
                    }
                })
            },
        ) {
            OutlinedButton(onClick = { confirmarRestauracion = null }, shape = RoundedCornerShape(50), modifier = Modifier.fillMaxWidth()) {
                Text("Cancelar")
            }
        }
    }
}

@Composable
private fun SavedCartCard(
    cart: SavedCart,
    /** hz:83064746:D5: una tarjeta ya pagó esta venta (aprobada tarde); null = no. */
    cobradoConTarjetaEn: Long?,
    onRestore: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(AvoqadoTheme.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = cart.name,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "${cart.items.size} producto${if (cart.items.size == 1) "" else "s"}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        cobradoConTarjetaEn?.let {
            Text("Ya se cobró con tarjeta el ${com.avoqado.pos.pos.presentation.cart.horaDelCobro(it)}: búscalo en Ventas.",
                style = MaterialTheme.typography.bodySmall, color = Warning)
        } ?: cart.cobroIniciadoEn?.let { inicio ->
            val hora = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(inicio))
            Text("Cobro iniciado a las $hora: revisa Ventas antes de cobrarlo otra vez.",
                style = MaterialTheme.typography.bodySmall, color = Warning)
        }
        cart.motivoPagarDespues?.let {
            Text("No se pudo dejar para después: ${com.avoqado.pos.core.data.network.ServerErrorText.paraQuienRevisa(it)}", style = MaterialTheme.typography.bodySmall, color = Warning)
        }

        cart.items.take(3).forEach { item ->
            Text(
                text = item.resumenEnLista,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (cart.items.size > 3) {
            Text(
                text = "+${cart.items.size - 3} más...",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
        ) {
            PrimaryButton(
                text = "Restaurar",
                onClick = onRestore,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(
                onClick = onDelete,
                modifier = Modifier
                    .weight(1f)
                    .height(AvoqadoTheme.dimensions.buttonLarge),
                shape = RoundedCornerShape(50),
            ) {
                Text(
                    text = "Eliminar",
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}
