package com.avoqado.pos.pos.presentation.product

import androidx.compose.ui.draw.alpha
import com.avoqado.pos.pos.domain.VigenciaDelDescuento
import com.avoqado.pos.pos.domain.notaDelExtra
import com.avoqado.pos.pos.domain.paraOfrecer
import com.avoqado.pos.pos.domain.ponerNotaAlExtra
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet

import com.avoqado.pos.designsystem.components.CantidadTecleable
import com.avoqado.pos.designsystem.components.CircleBackButton
import com.avoqado.pos.designsystem.components.HojaConAtajo
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.filled.AttachMoney
import androidx.compose.material.icons.filled.CardGiftcard
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.LocalOffer
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.panelEncima
import com.avoqado.pos.designsystem.components.sinElegirseConTab
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.pos.data.model.conDescuento
import com.avoqado.pos.pos.presentation.cart.LineaDelAutomatico
import com.avoqado.pos.pos.presentation.cart.precioSobreSuRebaja
import com.avoqado.pos.pos.domain.gruposConOpciones
import com.avoqado.pos.pos.domain.restarExtra
import com.avoqado.pos.pos.domain.sumarExtra
import com.avoqado.pos.pos.domain.MENSAJE_SUBIR_PRECIO
import com.avoqado.pos.pos.domain.ajusteAGuardar
import com.avoqado.pos.pos.domain.AccesoAlAjuste
import com.avoqado.pos.pos.domain.ajusteDePrecioPermitido
import com.avoqado.pos.pos.domain.avisoDeLaFilaDeAjuste
import com.avoqado.pos.pos.domain.vigencia
import com.avoqado.pos.pos.presentation.cart.NINGUN_DESCUENTO_AHORA
import com.avoqado.pos.pos.presentation.cart.rememberAhoraDelNegocio
import com.avoqado.pos.tables.presentation.ChipElegible
import com.avoqado.pos.tables.presentation.EN_EL_LOCAL
import com.avoqado.pos.tables.presentation.PARA_LLEVAR
import com.avoqado.pos.tables.presentation.etiquetaDelTipoDeOrden
import kotlinx.coroutines.flow.update

/**
 * Product detail panel matching iOS.
 * - Tablet: side panel overlay sliding from right (400dp width)
 * - Phone: ModalBottomSheet
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProductDetailPanel(
    product: Product,
    isTablet: Boolean = true,
    /** En qué orden se pinta contra los demás paneles de su pantalla ([panelEncima]). */
    lugar: Int = 1,
    discounts: List<Discount> = emptyList(),
    /** hz:2eb4740a:D2: el momento del negocio, para los descuentos con días u horas ([com.avoqado.pos.pos.presentation.cart.CartViewModel.ahoraDelNegocio]). */
    ahora: () -> java.time.ZonedDateTime = { com.avoqado.pos.core.util.VenueTimeZone.now() },
    /** f998c8: «Pedir motivo en los descuentos» del negocio. Apagado (Mesas, pruebas) ⇒ el panel se porta como siempre. */
    motivos: com.avoqado.pos.pos.domain.MotivosDeDescuento = com.avoqado.pos.pos.domain.MotivosDeDescuento.APAGADO,
    onAddToCart: (
        quantity: Int,
        modifiers: List<SelectedModifier>,
        note: String?,
        isCortesia: Boolean,
        cortesiaReason: String?,
        priceAdjustment: Int?,
        discountId: String?,
        motivo: com.avoqado.pos.pos.domain.MotivoElegido?,
    ) -> Unit,
    onDismiss: () -> Unit,
    /** Encargo 1afe04: qué hace la fila «Ajuste de precio» (permiso / PIN del encargado; en Mesas no sale). */
    ajusteDePrecio: AccesoAlAjuste = AccesoAlAjuste.LIBRE,
    /** D40: ofrecer «+ Nota» en cada parte elegida. false donde la nota no viaja (negocio con vales por área, Codex r1 #3/#4). */
    conNotaPorParte: Boolean = true,
    /**
     * Las teclas de la hoja del teléfono, que es otra ventana y no pasa por `MainActivity.dispatchKeyEvent`. El cobro pasa
     * el lector de la pistola (`CartViewModel.procesarTecla`): sin él, un código leído con la hoja abierta se perdía en
     * silencio (pizarrón D5, 17-nov). La cuenta de la mesa hace lo mismo (16-dic). El default sólo protege la casilla de cantidad.
     */
    teclasDeLaHoja: (android.view.KeyEvent) -> Boolean = { evento ->
        com.avoqado.pos.designsystem.components.CasillaDeCantidad.activa &&
            com.avoqado.pos.pos.data.LectorHidBus.esTeclaFisicaQueEscribe(evento)
    },
    /** La nota, la cortesía o el motivo está a medio escribir (o ya no): Cobrar no deja que un disparo los borre (hz:bddf63f4:D1). */
    aMedias: (Boolean) -> Unit = {},
    /** Sólo opciones, cantidad y nota: sin descuento, ajuste de precio ni cortesía («Agregar productos» a la cuenta de una cita, hz:nube0000:na59c6c6). */
    soloOpciones: Boolean = false,
    /** hz:0dc01bdd:D5: ver [NoteSubView]. */
    conNotasRapidas: Boolean = true,
    /** hz:3d4be3d8:D3: el descuento automático de cuando se abrió: con él se leen el precio y el botón, y quien abre el panel agrega con éste. */
    automatico: AutomaticoDelRenglon? = null,
) {
    if (isTablet) {
        // En tablet es un panel, no una hoja modal: sin esto, «Atrás» con la ficha abierta mandaba el POS al fondo, y en Mesas
        // intentaba salir de la mesa (hz:310453f8:D12).
        BackHandler(onBack = onDismiss)
        // iPad-style: side panel overlay from right
        Box(
            modifier = Modifier
                .fillMaxSize()
                .panelEncima(lugar)
                .background(Color.Black.copy(alpha = 0.3f))
                .sinElegirseConTab()
                .clickable(onClick = onDismiss),
        ) {
            Box(
                modifier = Modifier
                    .align(com.avoqado.pos.pos.presentation.ladoDelPanel())
                    .width(400.dp)
                    .fillMaxHeight()
                    // 🔴 Sin esto el contenido se mete DEBAJO de la barra de
                    // estado: en la D3 el precio del producto chocaba con el
                    // reloj y el primer modificador salía cortado.
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .shadow(8.dp)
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
                ProductDetailContent(
                    product = product,
                    discounts = discounts,
                    ahora = ahora,
                    motivos = motivos,
                    onAddToCart = onAddToCart,
                    onDismiss = onDismiss,
                    ajusteDePrecio = ajusteDePrecio,
                    conNotaPorParte = conNotaPorParte,
                    aMedias = aMedias,
                    soloOpciones = soloOpciones,
                    conNotasRapidas = conNotasRapidas,
                    automatico = automatico,
                )
            }
        }
    } else {
        // iPhone-style: bottom sheet
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        AvoqadoModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState,
            // Sin esto Material atiende «Atrás» por su cuenta (en Android 16 le gana al de adentro) y cerraba la ficha entera desde
            // una sub-vista (hz:310453f8:D12). En WINDOWS no hay «Atrás» y su Esc se queda como estaba.
            alAtras = if (com.avoqado.pos.designsystem.components.LocalEsEscritorio.current) null else onDismiss,
        ) {
            com.avoqado.pos.designsystem.components.ImmersiveWindow()
            // La hoja es otra ventana: sus teclas no pasan por MainActivity. Con la casilla de cantidad activa, una tecla
            // física (la pistola) tampoco le llega aquí (Codex r3 #2, r5 #1); el lector de la pistola ya lo decide igual.
            com.avoqado.pos.giftcards.presentation.LectorHidDeLaVentana(teclasDeLaHoja)
            ProductDetailContent(
                product = product,
                discounts = discounts,
                ahora = ahora,
                motivos = motivos,
                onAddToCart = onAddToCart,
                onDismiss = onDismiss,
                ajusteDePrecio = ajusteDePrecio,
                conNotaPorParte = conNotaPorParte,
                aMedias = aMedias,
                soloOpciones = soloOpciones,
                conNotasRapidas = conNotasRapidas,
                automatico = automatico,
                // En Windows la hoja ya trae su X, que sigue a la vista en Nota, Cortesía, Precio y Descuentos (Codex r1 #3).
                conX = !com.avoqado.pos.designsystem.components.LocalEsEscritorio.current,
            )
        }
    }
}

/**
 * hz:2790c379:D8: la ficha abierta se queda con el producto con que se abrió. La lista se refresca sola, y releerlo con la pistola o tocarlo
 * otra vez traía el precio nuevo con los extras ya elegidos en el viejo: el mismo extra a dos precios, y se cobraba más de lo que se veía.
 */
@Composable
internal fun productoDeLaFicha(elegido: Product): Product = remember(elegido.id) { elegido }

// MARK: - Sub-view navigation state

private enum class DetailSubView {
    MAIN, DISCOUNTS, PRICE_ADJUST, CORTESIA, NOTE, MOTIVO,
    /** D40: la nota de UNA parte (opción elegida de un grupo). */
    NOTA_DE_PARTE,
}

// MARK: - Main content (shared between side panel and bottom sheet)

// Todo lo elegido aquí es DE ESTE producto: si la pistola trae otro con la ficha abierta, la ficha empieza de cero. Sin la
// llave, el té heredaba la cantidad y los extras del café (con sus ids y su precio) y así llegaban al carrito (pizarrón D3, 17-nov).
@Composable
private fun ProductDetailContent(
    product: Product,
    discounts: List<Discount>,
    ahora: () -> java.time.ZonedDateTime,
    motivos: com.avoqado.pos.pos.domain.MotivosDeDescuento,
    onAddToCart: (Int, List<SelectedModifier>, String?, Boolean, String?, Int?, String?, com.avoqado.pos.pos.domain.MotivoElegido?) -> Unit,
    onDismiss: () -> Unit,
    conX: Boolean = true,
    ajusteDePrecio: AccesoAlAjuste = AccesoAlAjuste.LIBRE,
    conNotaPorParte: Boolean = true,
    aMedias: (Boolean) -> Unit = {},
    soloOpciones: Boolean = false,
    conNotasRapidas: Boolean = true,
    automatico: AutomaticoDelRenglon? = null,
) = key(product.id) {
    val addToCartTapThrottleMs = 800L
    val selectedModifiers = remember { mutableStateListOf<SelectedModifier>() }
    var quantity by remember { mutableIntStateOf(1) }
    var lastAddToCartTapAt by remember { mutableLongStateOf(0L) }
    var note by remember { mutableStateOf<String?>(null) }
    var priceAdjustment by remember { mutableStateOf<Int?>(null) }
    var isCortesia by remember { mutableStateOf(false) }
    var cortesiaReason by remember { mutableStateOf<String?>(null) }
    var selectedDiscountId by remember { mutableStateOf<String?>(null) }
    var currentSubView by remember { mutableStateOf(DetailSubView.MAIN) }
    // D40: a qué parte (grupo + opción) se le está escribiendo la nota.
    var parteConNota by remember { mutableStateOf<Pair<com.avoqado.pos.pos.data.model.ProductModifierGroup, com.avoqado.pos.pos.data.model.Modifier>?>(null) }

    // El precio que se lee es el del renglón que va a entrar, con la misma cuenta del carrito (hz:3d4be3d8:D3).
    val asiEntra = CartItem(
        type = CartItemType.ProductItem(product.id), name = product.name, unitPrice = product.priceInCents, quantity = quantity,
        selectedModifiers = selectedModifiers.toList(), isCortesia = isCortesia, priceAdjustment = priceAdjustment, automatico = automatico,
    ).conDescuento(discounts.firstOrNull { it.id == selectedDiscountId })

    // Validate: can add to cart? (required modifier groups must be satisfied)
    val missingRequiredGroups = product.gruposConOpciones
        .filter { com.avoqado.pos.pos.domain.faltaElegir(selectedModifiers, it) }
        .map { it.name }
    val canAddToCart = missingRequiredGroups.isEmpty()

    // D20 (WINDOWS): Esc cierra la ficha; en Cortesía, Precio, Descuentos o Motivo regresa a la ficha, como su flecha. Con una
    // nota abierta, Esc es de la nota (NoteSubView). Es la barrera del panel: con él encima, F12 y F3 de la venta esperan.
    if (currentSubView != DetailSubView.NOTE && currentSubView != DetailSubView.NOTA_DE_PARTE) {
        HojaConAtajo(Key.Escape, activo = true) {
            if (currentSubView == DetailSubView.MAIN) onDismiss() else currentSubView = DetailSubView.MAIN
        }
    }
    // «Atrás» regresa a la ficha, como la flecha de cada sub-vista. Va antes del contenido: la nota registra el suyo después y gana.
    BackHandler(enabled = currentSubView != DetailSubView.MAIN) { currentSubView = DetailSubView.MAIN }
    // Nota, cortesía o motivo a medio escribir: cuentan como otra ventana, para que un disparo en la cuenta de la mesa no cierre la ficha y
    // los borre (hz:01dc5c72:D1, Codex r1 #2). No es `BarreraDeAtajos`: con dos barreras, Esc dejaría de atender a la nota.
    if (currentSubView != DetailSubView.MAIN) {
        androidx.compose.runtime.DisposableEffect(Unit) {
            com.avoqado.pos.bloqueo.PantallaDelPos.ventanasAbiertas.update { it + 1 }
            onDispose { com.avoqado.pos.bloqueo.PantallaDelPos.ventanasAbiertas.update { it - 1 } }
        }
        // «Descuentos» es una lista: no hay nada escrito que perder.
        if (currentSubView != DetailSubView.DISCOUNTS) androidx.compose.runtime.DisposableEffect(Unit) {
            aMedias(true)
            onDispose { aMedias(false) }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // Animated content switching between main view and sub-views
        AnimatedContent(
            targetState = currentSubView,
            label = "subview",
        ) { subView ->
            when (subView) {
                DetailSubView.MAIN -> {
                    MainDetailView(
                        product = product,
                        selectedModifiers = selectedModifiers,
                        quantity = quantity,
                        note = note,
                        priceAdjustment = priceAdjustment,
                        isCortesia = isCortesia,
                        cortesiaReason = cortesiaReason,
                        selectedDiscountId = selectedDiscountId,
                        asiEntra = asiEntra,
                        canAddToCart = canAddToCart,
                        missingRequiredGroups = missingRequiredGroups,
                        onDismiss = onDismiss,
                        conX = conX,
                        ajusteDePrecio = ajusteDePrecio,
                        soloOpciones = soloOpciones,
                        onQuantityChange = { quantity = it.coerceAtLeast(1) },
                        onModifierToggled = { modifier, isSelected, group ->
                            if (isSelected) {
                                if (!group.multipleSelect) {
                                    selectedModifiers.removeAll { it.groupId == group.id }
                                }
                                selectedModifiers.add(
                                    SelectedModifier(
                                        groupId = group.id,
                                        groupName = group.name,
                                        modifierId = modifier.id,
                                        modifierName = modifier.name,
                                        priceInCents = modifier.priceInCents,
                                    ),
                                )
                            } else {
                                selectedModifiers.removeAll {
                                    it.groupId == group.id && it.modifierId == modifier.id
                                }
                            }
                        },
                        // Grupo que deja repetir (encargo a508f4): − n + por opción. La lista guarda una entrada por vez.
                        onSumarExtra = { modifier, group ->
                            val nueva = sumarExtra(selectedModifiers.toList(), group, modifier)
                            selectedModifiers.clear()
                            selectedModifiers.addAll(nueva)
                        },
                        onRestarExtra = { modifier, group ->
                            val nueva = restarExtra(selectedModifiers.toList(), group, modifier)
                            selectedModifiers.clear()
                            selectedModifiers.addAll(nueva)
                        },
                        onNavigate = { currentSubView = it },
                        onNotaDeParte = if (!conNotaPorParte) null else ({ modifier, group ->
                            parteConNota = group to modifier
                            currentSubView = DetailSubView.NOTA_DE_PARTE
                        }),
                        onAddToCart = {
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastAddToCartTapAt < addToCartTapThrottleMs) {
                                return@MainDetailView
                            }
                            lastAddToCartTapAt = now
                            // f998c8: con «Pedir motivo» y un descuento o ajuste puesto a mano, primero el motivo (como Toast).
                            if (motivos.sePide && !isCortesia && (selectedDiscountId != null || priceAdjustment != null)) {
                                currentSubView = DetailSubView.MOTIVO
                                return@MainDetailView
                            }
                            onAddToCart(
                                quantity,
                                selectedModifiers.toList(),
                                note,
                                isCortesia,
                                cortesiaReason,
                                priceAdjustment,
                                selectedDiscountId,
                                null,
                            )
                        },
                    )
                }
                DetailSubView.MOTIVO -> {
                    MotivoSubView(
                        motivos = motivos.lista,
                        detalle = listOfNotNull(
                            selectedDiscountId?.let { id -> discounts.firstOrNull { it.id == id }?.name ?: "Descuento" },
                            priceAdjustment?.let { "Ajuste de precio" },
                        ).joinToString(" · "),
                        onConfirm = { motivo ->
                            onAddToCart(
                                quantity,
                                selectedModifiers.toList(),
                                note,
                                isCortesia,
                                cortesiaReason,
                                priceAdjustment,
                                selectedDiscountId,
                                motivo,
                            )
                        },
                        onBack = { currentSubView = DetailSubView.MAIN },
                    )
                }
                DetailSubView.NOTE -> {
                    NoteSubView(
                        currentNote = note ?: "",
                        onSave = { newNote ->
                            note = newNote.ifBlank { null }
                            currentSubView = DetailSubView.MAIN
                        },
                        onClear = {
                            note = null
                            currentSubView = DetailSubView.MAIN
                        },
                        onBack = { currentSubView = DetailSubView.MAIN },
                        conNotasRapidas = conNotasRapidas,
                    )
                }
                DetailSubView.NOTA_DE_PARTE -> {
                    val (grupo, opcion) = parteConNota ?: (null to null)
                    if (grupo == null || opcion == null) {
                        androidx.compose.runtime.LaunchedEffect(Unit) { currentSubView = DetailSubView.MAIN }
                    } else {
                        val guardar = { nueva: String? ->
                            val lista = ponerNotaAlExtra(selectedModifiers.toList(), grupo.id, opcion.id, nueva)
                            selectedModifiers.clear()
                            selectedModifiers.addAll(lista)
                            parteConNota = null
                            currentSubView = DetailSubView.MAIN
                        }
                        NoteSubView(
                            currentNote = notaDelExtra(selectedModifiers, grupo.id, opcion.id) ?: "",
                            title = "Nota de ${opcion.name}",
                            conNotasRapidas = conNotasRapidas,
                            ayuda = "Se mostrará ${if (conNotasRapidas) "en la cocina " else ""}debajo de «${opcion.name}».",
                            onSave = { guardar(it) },
                            onClear = { guardar(null) },
                            onBack = {
                                parteConNota = null
                                currentSubView = DetailSubView.MAIN
                            },
                        )
                    }
                }
                DetailSubView.CORTESIA -> {
                    CortesiaSubView(
                        currentReason = cortesiaReason,
                        onApply = { reason ->
                            isCortesia = true
                            cortesiaReason = reason
                            currentSubView = DetailSubView.MAIN
                        },
                        onClear = {
                            isCortesia = false
                            cortesiaReason = null
                            currentSubView = DetailSubView.MAIN
                        },
                        onBack = { currentSubView = DetailSubView.MAIN },
                    )
                }
                DetailSubView.PRICE_ADJUST -> {
                    PriceAdjustSubView(
                        originalPriceCents = product.priceInCents,
                        currentAdjustment = priceAdjustment,
                        onConfirm = { newPrice ->
                            priceAdjustment = newPrice
                            currentSubView = DetailSubView.MAIN
                        },
                        onClear = {
                            priceAdjustment = null
                            currentSubView = DetailSubView.MAIN
                        },
                        onBack = { currentSubView = DetailSubView.MAIN },
                    )
                }
                DetailSubView.DISCOUNTS -> {
                    DiscountsSubView(
                        discounts = discounts.filter {
                            it.appliesTo(
                                productId = (product.id),
                                categoryId = product.categoryId,
                            )
                        },
                        ahora = ahora,
                        selectedDiscountId = selectedDiscountId,
                        yaTraeUno = asiEntra.automaticoALaVista != null,
                        onSelect = { discountId ->
                            selectedDiscountId = if (selectedDiscountId == discountId) null else discountId
                        },
                        onBack = { currentSubView = DetailSubView.MAIN },
                    )
                }
            }
        }
    }
}

// MARK: - Main Detail View

@Composable
private fun MainDetailView(
    product: Product,
    selectedModifiers: List<SelectedModifier>,
    quantity: Int,
    note: String?,
    priceAdjustment: Int?,
    isCortesia: Boolean,
    cortesiaReason: String?,
    selectedDiscountId: String?,
    /** El renglón que va a entrar: de aquí sale el precio grande. */
    asiEntra: CartItem,
    canAddToCart: Boolean,
    /** Nombres de los grupos obligatorios que faltan — para decirlo, no callarlo. */
    missingRequiredGroups: List<String> = emptyList(),
    onDismiss: () -> Unit,
    conX: Boolean = true,
    ajusteDePrecio: AccesoAlAjuste = AccesoAlAjuste.LIBRE,
    soloOpciones: Boolean = false,
    onQuantityChange: (Int) -> Unit,
    onModifierToggled: (com.avoqado.pos.pos.data.model.Modifier, Boolean, com.avoqado.pos.pos.data.model.ProductModifierGroup) -> Unit,
    onSumarExtra: (com.avoqado.pos.pos.data.model.Modifier, com.avoqado.pos.pos.data.model.ProductModifierGroup) -> Unit,
    onRestarExtra: (com.avoqado.pos.pos.data.model.Modifier, com.avoqado.pos.pos.data.model.ProductModifierGroup) -> Unit,
    onNavigate: (DetailSubView) -> Unit,
    /** D40: abrir la nota de una parte elegida. null = esta ficha no ofrece nota por parte. */
    onNotaDeParte: ((com.avoqado.pos.pos.data.model.Modifier, com.avoqado.pos.pos.data.model.ProductModifierGroup) -> Unit)?,
    onAddToCart: () -> Unit,
) {
    var showMissingRequired by remember { mutableStateOf(false) }

    // imePadding: la cantidad se teclea en la barra de abajo. En la tableta ya lo pone MainActivity (y esto aplica 0); en el
    // teléfono el panel es una hoja, otra ventana, y sin esto el teclado taparía la cantidad y «Agregar» (Codex r2 #5).
    Column(modifier = Modifier.fillMaxSize().imePadding()) {
        if (showMissingRequired && missingRequiredGroups.isNotEmpty()) {
            Text(
                text = "Falta elegir: ${missingRequiredGroups.joinToString(", ")}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.xs),
            )
        }
        // Scrollable content
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 100.dp), // Clear bottom bar
        ) {
            // Header: close button + price + name + category
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(AvoqadoTheme.spacing.xl),
                verticalAlignment = Alignment.Top,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    // Display price (large)
                    Text(
                        text = formatMoneyFromCents(asiEntra.precioSobreSuRebaja),
                        style = MaterialTheme.typography.headlineLarge.copy(
                            fontWeight = FontWeight.Bold,
                            fontSize = 28.sp,
                        ),
                        color = if (isCortesia) {
                            Color(0xFF34C759)
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                    )
                    LineaDelAutomatico(asiEntra)

                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxs))

                    // Product name
                    Text(
                        text = product.name,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )

                    // Category name
                    product.category?.name?.let { categoryName ->
                        Text(
                            text = categoryName,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                // Close button (circle with gray bg)
                if (conX) IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .size(36.dp)
                        .background(
                            MaterialTheme.colorScheme.surfaceVariant,
                            CircleShape,
                        ),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "Cerrar",
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            HorizontalDivider()

            // Modifier groups
            product.gruposConOpciones.forEach { group ->
                ModifierGroupSection(
                    group = group,
                    selectedModifiers = selectedModifiers,
                    onModifierToggled = { modifier, isSelected ->
                        onModifierToggled(modifier, isSelected, group)
                    },
                    onSumar = { modifier -> onSumarExtra(modifier, group) },
                    onRestar = { modifier -> onRestarExtra(modifier, group) },
                    // D40: «+ Nota» debajo de cada opción elegida («sin cebolla» sólo al Consomé).
                    onNota = onNotaDeParte?.let { abrir -> { modifier -> abrir(modifier, group) } },
                )
            }

            // SKU (if available)
            if (!product.sku.isNullOrEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AvoqadoTheme.spacing.xl, vertical = AvoqadoTheme.spacing.md),
                ) {
                    Text(
                        text = "SKU",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    Text(
                        text = product.sku,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Inventory (if tracked)
            if (product.trackInventory == true) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AvoqadoTheme.spacing.xl, vertical = AvoqadoTheme.spacing.md),
                ) {
                    Text(
                        text = "Inventario",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    val qty = product.availableQuantity
                    Text(
                        text = if (qty != null) "Disponible: $qty" else "Sin límite",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (qty != null && qty <= 0) {
                            Color(0xFFFF3B30)
                        } else {
                            Color(0xFF34C759)
                        },
                    )
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.sm))

            // Toggle option rows
            if (!soloOpciones) {
                ToggleOptionRow(
                    icon = Icons.Filled.LocalOffer,
                    title = "Descuentos",
                    subtitle = if (selectedDiscountId != null) "1 descuento aplicado" else null,
                    onClick = { onNavigate(DetailSubView.DISCOUNTS) },
                )
                HorizontalDivider(modifier = Modifier.padding(start = 56.dp))
            }

            // Encargo 1afe04 (founder «A», como Toast): bajar un precio a mano pide «Aplicar descuentos en TPV» o el PIN del encargado
            // al cobrar. Sin permiso ni PIN, la fila se ve y dice por qué (no abre). En Mesas no sale: la cuenta no guarda el ajuste.
            if (!soloOpciones && ajusteDePrecio != AccesoAlAjuste.NO_APLICA) {
                ToggleOptionRow(
                    icon = Icons.Filled.AttachMoney,
                    title = "Ajuste de precio",
                    subtitle = priceAdjustment?.let { formatMoney(it / 100.0) } ?: avisoDeLaFilaDeAjuste(ajusteDePrecio),
                    onClick = {
                        if (ajusteDePrecio != AccesoAlAjuste.LO_APLICA_UN_GERENTE) onNavigate(DetailSubView.PRICE_ADJUST)
                    },
                )
                HorizontalDivider(modifier = Modifier.padding(start = 56.dp))
            }

            if (!soloOpciones) {
                ToggleOptionRow(
                    icon = Icons.Filled.CardGiftcard,
                    title = "Cortesía",
                    subtitle = if (isCortesia) (cortesiaReason ?: "Activado") else null,
                    onClick = { onNavigate(DetailSubView.CORTESIA) },
                )
                HorizontalDivider(modifier = Modifier.padding(start = 56.dp))
            }

            ToggleOptionRow(
                icon = Icons.AutoMirrored.Filled.NoteAdd,
                title = "Nota del producto",
                subtitle = note,
                onClick = { onNavigate(DetailSubView.NOTE) },
            )
        }

        // Sticky bottom bar: quantity selector + add to cart
        HorizontalDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(
                    horizontal = AvoqadoTheme.spacing.xl,
                    vertical = AvoqadoTheme.spacing.md,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
        ) {
            // Quantity selector
            Row(
                modifier = Modifier
                    .background(
                        MaterialTheme.colorScheme.surfaceVariant,
                        RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                    )
                    .padding(horizontal = AvoqadoTheme.spacing.xxs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = { onQuantityChange(quantity - 1) },
                    enabled = quantity > 1,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        Icons.Filled.Remove,
                        contentDescription = "Menos",
                        modifier = Modifier.size(18.dp),
                    )
                }
                CantidadTecleable(cantidad = quantity, onCantidad = onQuantityChange)
                IconButton(
                    onClick = { onQuantityChange(quantity + 1) },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        Icons.Filled.Add,
                        contentDescription = "Más",
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            // Add to cart button — bloqueado NO significa mudo: si faltan
            // modificadores obligatorios, el toque lo dice. El "Requerido 0/1"
            // vive arriba del panel, lejos del botón que el mesero acaba de
            // tocar, así que sin esto parecía que la app no respondía.
            Box(modifier = Modifier.weight(1f)) {
                PrimaryButton(
                    text = when {
                        // Arriba está el precio completo: con cuánto entra lo dice el botón, como al pesar (hz:3d4be3d8:D3).
                        asiEntra.automaticoALaVista != null -> "Agregar • ${formatMoneyFromCents(asiEntra.totalPrice)}"
                        soloOpciones -> "Agregar"
                        else -> "Agregar al carrito"
                    },
                    onClick = onAddToCart,
                    enabled = canAddToCart,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (!canAddToCart) {
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { showMissingRequired = true },
                    )
                }
            }
        }
    }
}

// MARK: - Toggle Option Row

@Composable
private fun ToggleOptionRow(
    icon: ImageVector,
    title: String,
    subtitle: String?,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = AvoqadoTheme.spacing.xl, vertical = AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )

        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.lg))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Icon(
            imageVector = Icons.Filled.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

// MARK: - Sub-view Header

@Composable
private fun SubViewHeader(
    title: String,
    onBack: () -> Unit,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AvoqadoTheme.spacing.xl, vertical = AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircleBackButton(onClick = onBack)

        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))

        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
        )

        if (actionLabel != null && onAction != null) {
            Text(
                text = actionLabel,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.clickable(onClick = onAction),
            )
        }
    }
    HorizontalDivider()
}

// MARK: - Note Sub-View

/**
 * La nota tras tocar una nota rápida, sin pasar de [max] caracteres — el mismo tope del campo, que las notas rápidas
 * se saltaban (D5, mesas40). Un emoji son dos `Char`: el corte nunca deja media pareja suelta.
 */
internal fun notaConNotaRapida(actual: String, chip: String, max: Int): String {
    // D20: la nota rápida se prende y se apaga: si ya está, el toque la quita (antes se repetía: «Sin cebolla, Sin cebolla»).
    if (tieneNotaRapida(actual, chip)) return partesDeLaNota(actual).filterNot { it.equals(chip, ignoreCase = true) }.joinToString(", ")
    val nota = (if (actual.isBlank()) chip else "$actual, $chip").take(max)
    return if (nota.isNotEmpty() && nota.last().isHighSurrogate()) nota.dropLast(1) else nota
}

/** El tope de la nota de un producto, el mismo del campo. */
internal const val MAX_DE_LA_NOTA = 200

/**
 * hz:0dc01bdd:D3: qué ofrece el renglón de un producto: la nota de entrega que ya trae (para quitarla) o «Para llevar» si la cuenta se queda
 * ahí. null = nada: en una cuenta «Recoger», «En el local» en cada renglón se leía como que la contradecía.
 */
internal fun notaDeEntrega(nota: String?, orderType: String): String? =
    NOTAS_DE_ENTREGA.firstOrNull { tieneNotaRapida(nota.orEmpty(), it) }
        ?: PARA_LLEVAR.takeIf { etiquetaDelTipoDeOrden(null, orderType) == EN_EL_LOCAL }

private val NOTAS_DE_ENTREGA = listOf(PARA_LLEVAR, EN_EL_LOCAL)

/**
 * hz:0dc01bdd:D3: la nota tras tocar [chip] («Para llevar» o «En el local»), nunca las dos. null = no cabe completa: a medias, la cocina no
 * la entendería. Aparte de [notaConNotaRapida], que corta en [max] y rehace las comas («1,5 kg» quedaba «1, 5 kg»): lo que escribió el
 * MESERO vuelve igual (Codex r1 #9).
 */
internal fun notaConEntrega(actual: String, chip: String, max: Int): String? {
    val partes = actual.split(",")
    val otras = partes.filterNot { parte -> NOTAS_DE_ENTREGA.any { it.equals(parte.trim(), ignoreCase = true) } }
    val sinEntrega = if (otras.size == partes.size) actual else otras.joinToString(",").trimStart()
    if (tieneNotaRapida(actual, chip)) return sinEntrega
    return (if (sinEntrega.isBlank()) chip else "$sinEntrega, $chip").takeIf { it.length <= max }
}

private fun partesDeLaNota(nota: String) = nota.split(",").map { it.trim() }.filter { it.isNotEmpty() }

internal fun tieneNotaRapida(nota: String, chip: String) = partesDeLaNota(nota).any { it.equals(chip, ignoreCase = true) }

/**
 * D20: la nota es de una línea (así sale en el ticket y en la cocina): Enter, o un salto pegado, no entra. Sin saltos el valor
 * pasa tal cual, con la composición del teclado en pantalla intacta.
 */
internal fun sinSaltos(v: TextFieldValue): TextFieldValue {
    fun esSalto(c: Char) = c == '\n' || c == '\r'
    if (v.text.none(::esSalto)) return v
    fun antes(i: Int) = v.text.take(i).count(::esSalto)
    return TextFieldValue(v.text.filterNot(::esSalto), TextRange(v.selection.start - antes(v.selection.start), v.selection.end - antes(v.selection.end)))
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
// `internal` (no `private`) porque el panel de detalle del articulo DEL CARRITO
// (CheckoutScreen.CartItemDetailContent) reusa esta misma sub-vista: la nota se
// escribe igual antes y despues de agregar al carrito, como en iOS.
@Composable
internal fun NoteSubView(
    currentNote: String,
    onSave: (String) -> Unit,
    onClear: () -> Unit,
    onBack: () -> Unit,
    /** D40: la misma pantalla sirve para la nota de una parte («Nota de Consomé»). */
    title: String = "Nota del producto",
    /** hz:0dc01bdd:D5: las «Notas rápidas» y la cocina son de comida; false en los giros de `giroSinComida`. */
    conNotasRapidas: Boolean = true,
    ayuda: String = "Agrega una nota para este producto. Se mostrará en el ticket${if (conNotasRapidas) " y en la cocina" else ""}.",
) {
    // D20: el cursor empieza al final de la nota que ya tenía (con el foco solo, quedaba al principio).
    var campo by remember { mutableStateOf(TextFieldValue(currentNote, TextRange(currentNote.length))) }
    val text = campo.text
    // D20 (WINDOWS): se escribe sin darle clic al campo. En Android no: el teclado en pantalla saldría encima de las notas rápidas.
    val foco = remember { FocusRequester() }
    if (LocalEsEscritorio.current) LaunchedEffect(Unit) { foco.requestFocus() }
    // D20 (WINDOWS): Esc = la flecha de regresar, salvo con texto SIN GUARDAR: ahí no cierra ni lo borra (D10: la nota no se
    // pierde por accidente). Es la barrera del panel mientras la nota está abierta.
    HojaConAtajo(Key.Escape, activo = text == currentNote, accion = onBack)
    // «Atrás» igual: con texto sin guardar no cierra ni lo borra; sin cambios, sigue a quien abrió la nota.
    BackHandler(enabled = text != currentNote) {}
    val quickNotes = listOf(
        "Sin hielo", "Extra caliente", "Sin azúcar",
        PARA_LLEVAR, "Sin cebolla", "Extra picante",
    )

    // El teclado NO tapa el boton "Guardar nota" (defecto medido en la Sunmi D3)
    // gracias al ajuste GLOBAL: `MainActivity` para la ventana principal y
    // `ImmersiveWindow` para las hojas. Aqui no se repite a proposito — si se
    // pusiera otra vez, se sumaria dos veces dentro de una hoja.
    Column(modifier = Modifier.fillMaxSize()) {
        SubViewHeader(
            title = title,
            onBack = onBack,
            actionLabel = if (text.isNotEmpty()) "Eliminar" else null,
            onAction = onClear,
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = AvoqadoTheme.spacing.xl)
                .verticalScroll(rememberScrollState()),
        ) {
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))

            Text(
                text = ayuda,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))

            OutlinedTextField(
                value = campo,
                onValueChange = { nuevo -> sinSaltos(nuevo).let { if (it.text.length <= MAX_DE_LA_NOTA) campo = it } },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(120.dp)
                    .focusRequester(foco),
                placeholder = { Text("Escribe una nota...") },
            )

            Text(
                text = "${text.length}/$MAX_DE_LA_NOTA",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .align(Alignment.End)
                    .padding(top = AvoqadoTheme.spacing.xxs),
            )

            if (conNotasRapidas) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

                // Quick note chips
                Text(
                    text = "Notas rápidas",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

                androidx.compose.foundation.layout.FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                ) {
                    quickNotes.forEach { chip ->
                        // D20: prendida (ya está en la nota) se ve invertida, y otro toque la quita.
                        val nueva = if (chip == PARA_LLEVAR) notaConEntrega(text, chip, MAX_DE_LA_NOTA) else notaConNotaRapida(text, chip, MAX_DE_LA_NOTA)
                        ChipElegible(chip, puesta = tieneNotaRapida(text, chip), habilitada = nueva != null) {
                            if (nueva != null) campo = TextFieldValue(nueva, TextRange(nueva.length))
                        }
                    }
                }
            }
        }

        // Save button
        HorizontalDivider()
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AvoqadoTheme.spacing.xl),
        ) {
            PrimaryButton(
                text = "Guardar nota",
                onClick = { onSave(text.trim()) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

// MARK: - Cortesia Sub-View

private val cortesiaReasons = listOf(
    "Error de entrada",
    "El cliente cambió de parecer",
    "Reclamo del cliente",
    "Amigos y familia",
    "Descuento de empleado",
    "Especial del administrador",
)

@Composable
private fun CortesiaSubView(
    currentReason: String?,
    onApply: (String) -> Unit,
    onClear: () -> Unit,
    onBack: () -> Unit,
) {
    var selectedReason by remember { mutableStateOf(currentReason) }

    Column(modifier = Modifier.fillMaxSize()) {
        SubViewHeader(
            title = "Cortesía",
            onBack = onBack,
            actionLabel = if (currentReason != null) "Eliminar" else null,
            onAction = onClear,
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = AvoqadoTheme.spacing.xl)
                .verticalScroll(rememberScrollState()),
        ) {
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))

            Text(
                text = "Selecciona un motivo para aplicar la cortesía. El producto tendrá un precio de \$0.00.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

            cortesiaReasons.forEach { reason ->
                val isSelected = selectedReason == reason
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { selectedReason = reason }
                        .padding(vertical = AvoqadoTheme.spacing.md),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Radio circle
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .background(
                                if (isSelected) MaterialTheme.colorScheme.primary
                                else Color.Transparent,
                                CircleShape,
                            )
                            .then(
                                if (!isSelected) {
                                    Modifier.background(
                                        Color.Transparent,
                                        CircleShape,
                                    )
                                } else Modifier,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(if (isSelected) 10.dp else 22.dp)
                                .background(
                                    if (isSelected) Color.White else Color.Transparent,
                                    CircleShape,
                                )
                                .then(
                                    if (!isSelected) {
                                        Modifier.background(
                                            Color.Transparent,
                                            CircleShape,
                                        )
                                    } else Modifier,
                                ),
                        )
                        if (!isSelected) {
                            Box(
                                modifier = Modifier
                                    .size(24.dp)
                                    .background(Color.Transparent, CircleShape)
                                    .then(
                                        Modifier.background(
                                            Color.Transparent,
                                            CircleShape,
                                        ),
                                    ),
                            ) {
                                // outline circle
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(
                                            MaterialTheme.colorScheme.outlineVariant,
                                            CircleShape,
                                        )
                                        .padding(2.dp)
                                        .background(
                                            MaterialTheme.colorScheme.surface,
                                            CircleShape,
                                        ),
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))

                    Text(
                        text = reason,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }

        // Apply button
        HorizontalDivider()
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AvoqadoTheme.spacing.xl),
        ) {
            PrimaryButton(
                text = "Aplicar cortesía",
                onClick = { selectedReason?.let { onApply(it) } },
                enabled = selectedReason != null,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

// MARK: - Motivo del descuento (f998c8)

@Composable
private fun MotivoSubView(
    motivos: List<String>,
    detalle: String,
    onConfirm: (com.avoqado.pos.pos.domain.MotivoElegido) -> Unit,
    onBack: () -> Unit,
) {
    var elegido by remember { mutableStateOf<String?>(null) }
    var comentario by remember { mutableStateOf("") }
    Column(modifier = Modifier.fillMaxSize()) {
        SubViewHeader(title = "Motivo del descuento", onBack = onBack)
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = AvoqadoTheme.spacing.xl)
                .verticalScroll(rememberScrollState()),
        ) {
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
            Text(
                text = "El negocio pide un motivo para este descuento: $detalle.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
            com.avoqado.pos.pos.presentation.components.SelectorDeMotivo(
                motivos = motivos,
                elegido = elegido,
                comentario = comentario,
                onElegir = { elegido = it },
                onComentario = { comentario = it },
            )
        }
        HorizontalDivider()
        Box(modifier = Modifier.fillMaxWidth().padding(AvoqadoTheme.spacing.xl)) {
            PrimaryButton(
                text = "Agregar al carrito",
                onClick = { elegido?.let { onConfirm(com.avoqado.pos.pos.domain.MotivoElegido.de(it, comentario)) } },
                enabled = elegido != null,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

// MARK: - Price Adjustment Sub-View

@Composable
private fun PriceAdjustSubView(
    originalPriceCents: Int,
    currentAdjustment: Int?,
    onConfirm: (Int?) -> Unit,
    onClear: () -> Unit,
    onBack: () -> Unit,
) {
    var priceCents by remember { mutableIntStateOf(currentAdjustment ?: 0) }

    Column(modifier = Modifier.fillMaxSize()) {
        SubViewHeader(
            title = "Ajuste de precio",
            onBack = onBack,
            actionLabel = if (currentAdjustment != null) "Eliminar" else null,
            onAction = onClear,
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = AvoqadoTheme.spacing.xl),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

            // Original price (strikethrough)
            Text(
                text = "Precio original",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = formatMoney(originalPriceCents / 100.0),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textDecoration = TextDecoration.LineThrough,
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xl))

            // New price display
            Text(
                text = formatMoney(priceCents / 100.0),
                style = MaterialTheme.typography.headlineLarge.copy(
                    fontWeight = FontWeight.Bold,
                    fontSize = 40.sp,
                ),
            )

            // D12: el ajuste sólo baja el precio; si escribe más que el original, se dice por qué no se puede confirmar.
            if (priceCents > originalPriceCents) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                Text(
                    text = MENSAJE_SUBIR_PRECIO,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                )
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

            // Numeric keypad (3x4 grid)
            val buttons = listOf(
                listOf("1", "2", "3"),
                listOf("4", "5", "6"),
                listOf("7", "8", "9"),
                listOf("00", "0", "⌫"),
            )

            buttons.forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    row.forEach { label ->
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(56.dp)
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .clickable {
                                    when (label) {
                                        "⌫" -> priceCents /= 10
                                        "00" -> {
                                            val newVal = priceCents.toLong() * 100
                                            if (newVal <= 9999999) priceCents = newVal.toInt()
                                        }
                                        else -> {
                                            val digit = label.toInt()
                                            val newVal = priceCents.toLong() * 10 + digit
                                            if (newVal <= 9999999) priceCents = newVal.toInt()
                                        }
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.titleLarge,
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(1.dp))
            }
        }

        // Confirm button
        HorizontalDivider()
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AvoqadoTheme.spacing.xl),
        ) {
            PrimaryButton(
                text = "Confirmar precio",
                onClick = { onConfirm(ajusteAGuardar(priceCents, originalPriceCents)) },
                enabled = ajusteDePrecioPermitido(priceCents, originalPriceCents),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

// MARK: - Discounts Sub-View

@Composable
private fun DiscountsSubView(
    discounts: List<Discount>,
    ahora: () -> java.time.ZonedDateTime,
    selectedDiscountId: String?,
    /** El que puso la caja sola, que se lee en la ficha: la lista vacía no lo niega. */
    yaTraeUno: Boolean,
    onSelect: (String) -> Unit,
    onBack: () -> Unit,
) {
    var momento by rememberAhoraDelNegocio(ahora)
    val ofrecidos = remember(discounts) { discounts.paraOfrecer(momento, setOfNotNull(selectedDiscountId)) }
    Column(modifier = Modifier.fillMaxSize()) {
        SubViewHeader(
            title = "Descuentos",
            onBack = onBack,
        )

        if (ofrecidos.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(AvoqadoTheme.spacing.xl),
                contentAlignment = Alignment.Center,
            ) {
                // 🔴 El vacío GUÍA, no es un callejón sin salida (founder,
                // 2026-09-01): esta lista es sólo de descuentos por artículo o
                // categoría, y un venue que únicamente tiene descuentos de
                // "orden completa" la veía vacía y concluía que sus descuentos
                // no servían. Se dice dónde SÍ se aplican.
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = when {
                            yaTraeUno -> "No hay otro descuento para este producto"
                            discounts.isEmpty() -> "Este producto no tiene descuentos propios"
                            else -> NINGUN_DESCUENTO_AHORA
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                    Text(
                        text = "Los descuentos de toda la cuenta se aplican en el carrito, " +
                            "con «Agregar descuento».",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = AvoqadoTheme.spacing.xl),
            ) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                ofrecidos.forEach { discount ->
                    val isSelected = selectedDiscountId == discount.id
                    // Fuera de su hora sale en gris y el SERVIDOR no lo rechaza (28-dic): docs/decisiones-de-producto/precedentes.md
                    val fueraDeHora = if (isSelected) null else discount.vigencia(momento).razon
                    val gris = Modifier.alpha(if (fueraDeHora != null) 0.5f else 1f) // la razón no: se tiene que leer
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = fueraDeHora == null) {
                                momento = ahora()
                                // Su hora terminó con la ficha abierta: la fila ya lo dice. El elegido siempre se puede quitar.
                                if (isSelected || discount.vigencia(momento) == VigenciaDelDescuento.Disponible) onSelect(discount.id)
                            }
                            .padding(vertical = AvoqadoTheme.spacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // Checkbox (tap to select, tap again to deselect — single-select)
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .background(
                                    if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
                                    RoundedCornerShape(AvoqadoTheme.cornerRadius.sm),
                                )
                                .then(
                                    if (!isSelected) {
                                        Modifier.background(
                                            MaterialTheme.colorScheme.surface,
                                            RoundedCornerShape(AvoqadoTheme.cornerRadius.sm),
                                        )
                                    } else {
                                        Modifier
                                    },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (isSelected) {
                                Icon(
                                    imageVector = Icons.Filled.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.size(14.dp),
                                )
                            } else {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(
                                            Color.Transparent,
                                            RoundedCornerShape(AvoqadoTheme.cornerRadius.sm),
                                        ),
                                )
                            }
                        }

                        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
                        Text(text = "🏷️", style = MaterialTheme.typography.titleMedium, modifier = gris)
                        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = discount.name,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = gris,
                            )
                            fueraDeHora?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Text(
                            text = discount.displayValue,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = gris,
                        )
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}
